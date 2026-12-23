from __future__ import annotations

import base64
import os
import shutil
import subprocess
import tempfile
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import parse_qs

import requests
import torch
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse
from google.cloud import firestore
from starlette.background import BackgroundTask

APP_ID = "ca-app-pub-5788795477427268~5648279312"
REWARDED_AD_UNIT = "6159928558"
REWARD_AMOUNT = "1"
REWARD_ITEM = "Reward"
MAX_UPLOAD_BYTES = int(os.getenv("PUREVIDEO_MAX_UPLOAD_MB", "300")) * 1024 * 1024
SESSION_TTL_SECONDS = 15 * 60
KEYS_URL = "https://www.gstatic.com/admob/reward/verifier-keys.json"

app = FastAPI(title="PureVideo Cloud Processing API", version="1.0.0")
db = firestore.Client()
_key_cache: dict[int, object] = {}
_key_cache_at = 0.0
_key_lock = threading.Lock()
_separator = None
_separator_lock = threading.Lock()


def verifier_keys() -> dict[int, object]:
    """Fetch AdMob ECDSA public keys; cache for at most 12 hours."""
    global _key_cache, _key_cache_at
    with _key_lock:
        if _key_cache and time.time() - _key_cache_at < 12 * 60 * 60:
            return _key_cache
        response = requests.get(KEYS_URL, timeout=15)
        response.raise_for_status()
        keys = {}
        for item in response.json().get("keys", []):
            raw = base64.b64decode(item["base64"])
            keys[int(item["keyId"])] = serialization.load_der_public_key(raw)
        if not keys:
            raise RuntimeError("AdMob verification keys are unavailable.")
        _key_cache, _key_cache_at = keys, time.time()
        return _key_cache


def verify_ssv(raw_query: bytes) -> dict[str, str]:
    """Verify the untouched query prefix with Google's current ECDSA public key."""
    query = raw_query.decode("ascii")
    marker = "&signature="
    if marker not in query:
        raise ValueError("Missing SSV signature.")
    signed, tail = query.rsplit(marker, 1)
    if "&key_id=" not in tail:
        raise ValueError("Missing SSV key ID.")
    signature_text, key_id_text = tail.split("&key_id=", 1)
    if "&" in key_id_text:
        raise ValueError("Unexpected parameters after key_id.")
    values = {k: v[-1] for k, v in parse_qs(query, keep_blank_values=True).items()}
    signature = base64.urlsafe_b64decode(signature_text + "=" * (-len(signature_text) % 4))
    public_key = verifier_keys().get(int(key_id_text))
    if public_key is None:
        raise ValueError("Unknown AdMob key ID.")
    public_key.verify(signature, signed.encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    return values


def clean_filename(name: str) -> str:
    base = Path(name or "media").name
    cleaned = "".join(c for c in base if c.isalnum() or c in "._- ")[:100]
    return cleaned or "media"


def consume_rewarded_session(session_id: str) -> dict:
    ref = db.collection("cloud_sessions").document(session_id)
    transaction = db.transaction()

    @firestore.transactional
    def consume(txn):
        snapshot = ref.get(transaction=txn)
        if not snapshot.exists:
            raise HTTPException(404, "جلسة المعالجة غير موجودة.")
        data = snapshot.to_dict() or {}
        created = data.get("created_at", 0)
        if time.time() - float(created) > SESSION_TTL_SECONDS:
            raise HTTPException(410, "انتهت صلاحية جلسة الإعلان. أعيدي المحاولة.")
        if not data.get("rewarded"):
            raise HTTPException(402, "لم يتم تأكيد مكافأة الإعلان من Google بعد.")
        if data.get("consumed"):
            raise HTTPException(409, "استُخدمت هذه المكافأة من قبل.")
        txn.update(ref, {"consumed": True, "consumed_at": time.time()})
        return data

    return consume(transaction)


@app.get("/health")
def health():
    return {"ok": True, "service": "PureVideo Cloud", "engine": "Demucs htdemucs CPU"}


@app.post("/api/cloud/session")
def create_cloud_session():
    session_id = uuid.uuid4().hex
    nonce = secrets_token()
    db.collection("cloud_sessions").document(session_id).create({
        "nonce": nonce, "created_at": time.time(), "rewarded": False,
        "consumed": False, "transaction_id": None,
    })
    return {"session_id": session_id, "ssv_custom_data": nonce,
            "expires_in_seconds": SESSION_TTL_SECONDS}


def secrets_token() -> str:
    import secrets
    return secrets.token_urlsafe(32)


@app.get("/api/cloud/session/{session_id}")
def cloud_session_status(session_id: str):
    snapshot = db.collection("cloud_sessions").document(session_id).get()
    if not snapshot.exists:
        raise HTTPException(404, "جلسة المعالجة غير موجودة.")
    data = snapshot.to_dict() or {}
    if time.time() - float(data.get("created_at", 0)) > SESSION_TTL_SECONDS:
        raise HTTPException(410, "انتهت صلاحية جلسة الإعلان.")
    return {"rewarded": bool(data.get("rewarded")), "consumed": bool(data.get("consumed"))}


@app.get("/api/admob/ssv")
async def admob_ssv(request: Request):
    try:
        values = verify_ssv(request.scope.get("query_string", b""))
        if values.get("ad_unit") != REWARDED_AD_UNIT:
            raise ValueError("Unexpected ad unit.")
        if values.get("reward_amount") != REWARD_AMOUNT or values.get("reward_item") != REWARD_ITEM:
            raise ValueError("Unexpected reward configuration.")
        nonce = values.get("custom_data", "")
        transaction_id = values.get("transaction_id", "")
        if not nonce or not transaction_id:
            raise ValueError("Missing session nonce or transaction ID.")

        # Resolve the nonce, then atomically record the transaction and unlock
        # the matching one-time session. Duplicate Google retries are idempotent.
        matches = db.collection("cloud_sessions").where("nonce", "==", nonce).limit(1).stream()
        session = next(matches, None)
        if session is None:
            raise ValueError("Unknown or expired cloud session.")
        session_ref = session.reference
        transaction_ref = db.collection("admob_transactions").document(transaction_id)
        transaction = db.transaction()

        @firestore.transactional
        def grant_reward(txn):
            current = session_ref.get(transaction=txn)
            existing = transaction_ref.get(transaction=txn)
            if existing.exists:
                return False
            data = current.to_dict() or {}
            if time.time() - float(data.get("created_at", 0)) > SESSION_TTL_SECONDS:
                raise ValueError("Expired cloud session.")
            if data.get("nonce") != nonce:
                raise ValueError("Session nonce mismatch.")
            txn.create(transaction_ref, {"session_id": session.id, "verified_at": time.time()})
            txn.update(session_ref, {"rewarded": True, "transaction_id": transaction_id})
            return True

        grant_reward(transaction)
        return {"ok": True}
    except Exception as exc:
        # Invalid callbacks must not create an entitlement.
        raise HTTPException(400, "SSV verification failed.") from exc


def get_separator():
    global _separator
    if _separator is None:
        with _separator_lock:
            if _separator is None:
                torch.set_num_threads(max(1, os.cpu_count() or 2))
                try:
                    torch.set_num_interop_threads(1)
                except RuntimeError:
                    pass
                from demucs.api import Separator
                _separator = Separator(model="htdemucs", device="cpu",
                                       jobs=max(1, os.cpu_count() or 2), progress=False)
    return _separator


def process_media(source: Path, original_name: str, work: Path) -> Path:
    audio = work / "source.wav"
    vocals_dir = work / "separated"
    subprocess.run(["ffmpeg", "-nostdin", "-y", "-i", str(source), "-vn",
                    "-ac", "2", "-ar", "44100", str(audio)],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=600)
    separator = get_separator()
    with torch.inference_mode():
        _, stems = separator.separate_audio_file(str(audio))
    from demucs.audio import save_audio
    vocals = vocals_dir / "vocals.wav"
    vocals.parent.mkdir(parents=True, exist_ok=True)
    save_audio(stems["vocals"], str(vocals), samplerate=separator.samplerate, clip="rescale")
    is_video = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0",
         "-show_entries", "stream=codec_type", "-of", "csv=p=0", str(source)],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=True
    ).stdout.strip() == "video"
    output = work / ("PureVideo_" + Path(clean_filename(original_name)).stem +
                     (".mp4" if is_video else ".mp3"))
    if is_video:
        command = ["ffmpeg", "-nostdin", "-y", "-i", str(source), "-i", str(vocals),
                   "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
                   "-c:a", "aac", "-b:a", "192k", "-shortest",
                   "-movflags", "+faststart", str(output)]
    else:
        command = ["ffmpeg", "-nostdin", "-y", "-i", str(vocals), "-vn",
                   "-c:a", "libmp3lame", "-b:a", "192k", str(output)]
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL,
                   stderr=subprocess.PIPE, timeout=3600)
    if not output.is_file() or output.stat().st_size == 0:
        raise RuntimeError("Processing did not produce an output file.")
    return output


@app.post("/api/cloud/process")
async def cloud_process(session_id: str = Form(...), file: UploadFile = File(...)):
    # Entitlement is consumed atomically before accepting bytes; failed processing
    # does not permit replaying the same rewarded session.
    consume_rewarded_session(session_id)
    name = clean_filename(file.filename or "media")
    work = Path(tempfile.mkdtemp(prefix="purevideo-cloud-"))
    source = work / name
    size = 0
    try:
        with source.open("wb") as output:
            while chunk := await file.read(1024 * 1024):
                size += len(chunk)
                if size > MAX_UPLOAD_BYTES:
                    raise HTTPException(413, "الملف يتجاوز الحد الأقصى المسموح.")
                output.write(chunk)
        if size == 0:
            raise HTTPException(400, "الملف فارغ.")
        result = process_media(source, name, work)
        return FileResponse(
            result,
            media_type="video/mp4" if result.suffix == ".mp4" else "audio/mpeg",
            filename=result.name,
            background=BackgroundTask(shutil.rmtree, work, ignore_errors=True),
        )
    except HTTPException:
        shutil.rmtree(work, ignore_errors=True)
        raise
    except Exception as exc:
        shutil.rmtree(work, ignore_errors=True)
        raise HTTPException(500, "تعذرت معالجة الملف السحابي.") from exc
    finally:
        await file.close()
