# ملفات الرفع المباشر لـ GitHub (بناء EXE و APK تلقائياً)

## محتويات الحزمة:
1. `.github/workflows/build-windows-exe.yml` -> يبني برنامج اللابتوب `FastVocalSeparator.exe`.
2. `.github/workflows/build-android-apk.yml` -> يبني تطبيق الجوال `app-debug.apk`.
3. `Laptop_App/laptop_app.py` -> تطبيق اللابتوب الكامل بواجهة رسومية (CPU فقط).
4. `Mobile_Android/FastMobileCpuMdxEngine.kt` -> محرك الجوال الكامل (CPU فقط).

## طريقة الرفع:
- **لبناء نسخة اللابتوب:** ارفعي مجلد `.github` ومجلد `Laptop_App` إلى مستودع في GitHub، ثم ادخلي تبويب `Actions` وحمّلي `FastVocalSeparator-Windows-EXE`.
- **لبناء نسخة الجوال:** ضعي `FastMobileCpuMdxEngine.kt` في مجلد الكود بمشروع الأندرويد في مستودعك، وارفعي ملف `build-android-apk.yml` داخل `.github/workflows/`، ثم حمّلي `PureVideo-Android-APK` من تبويب `Actions`.
