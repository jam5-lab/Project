package com.purevideo.offline

import android.app.Activity
import android.content.Context
import android.util.Log
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig
import com.google.android.libraries.ads.mobile.sdk.rewarded.OnUserEarnedRewardListener
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAd
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.rewarded.ServerSideVerificationOptions
import java.util.concurrent.atomic.AtomicBoolean

/** Rewarded-ad helper. It never uploads files or grants cloud access by itself. */
object RewardedAdsManager {
    private const val TAG = "PureVideoRewardedAds"
    private val initializationStarted = AtomicBoolean(false)
    @Volatile private var initialized = false
    @Volatile private var rewardedAd: RewardedAd? = null

    /**
     * Call only after explicit cloud-processing and file-upload consent.
     * The backend-generated nonce is attached to Google's signed SSV callback.
     */
    fun loadAfterConsent(
        context: Context,
        ssvCustomData: String,
        onLoaded: () -> Unit,
        onFailed: (String) -> Unit
    ) {
        require(ssvCustomData.isNotBlank())
        val adUnitId = if (BuildConfig.DEBUG) {
            BuildConfig.ADMOB_TEST_REWARDED_AD_UNIT_ID
        } else {
            BuildConfig.ADMOB_REWARDED_AD_UNIT_ID
        }

        val loadAd = {
            RewardedAd.load(
                AdRequest.Builder(adUnitId).build(),
                object : AdLoadCallback<RewardedAd> {
                    override fun onAdLoaded(ad: RewardedAd) {
                        ad.setServerSideVerificationOptions(
                            ServerSideVerificationOptions("", ssvCustomData)
                        )
                        rewardedAd = ad
                        onLoaded()
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        rewardedAd = null
                        Log.w(TAG, "Rewarded ad load failed: ${error.message}")
                        onFailed(error.message)
                    }
                }
            )
        }

        if (initialized) {
            loadAd()
            return
        }

        if (initializationStarted.compareAndSet(false, true)) {
            Thread {
                try {
                    MobileAds.initialize(
                        context.applicationContext,
                        InitializationConfig.Builder(BuildConfig.ADMOB_APP_ID).build()
                    ) {
                        initialized = true
                        loadAd()
                    }
                } catch (error: Exception) {
                    initializationStarted.set(false)
                    Log.e(TAG, "Ad SDK initialization failed.", error)
                    onFailed(error.message ?: "تعذر تهيئة خدمة الإعلانات.")
                }
            }.start()
        } else {
            Thread {
                repeat(30) {
                    if (initialized) {
                        loadAd()
                        return@Thread
                    }
                    Thread.sleep(1_000)
                }
                onFailed("انتهت مهلة تهيئة خدمة الإعلانات.")
            }.start()
        }
    }

    /** The reward callback fires only after the SDK reports that the reward was earned. */
    fun show(
        activity: Activity,
        onReward: (amount: Int, rewardType: String) -> Unit,
        onUnavailable: (String) -> Unit
    ) {
        val ad = rewardedAd
        if (ad == null) {
            onUnavailable("إعلان المكافأة غير جاهز. أعيدي المحاولة.")
            return
        }
        rewardedAd = null
        var rewardEarned = false
        ad.adEventCallback = object : RewardedAdEventCallback {
            override fun onAdDismissedFullScreenContent() {
                if (!rewardEarned) onUnavailable("تم إغلاق الإعلان قبل إكماله. لم يتم رفع الملف.")
            }

            override fun onAdFailedToShowFullScreenContent(error: FullScreenContentError) {
                Log.w(TAG, "Rewarded ad failed to show: ${error.message}")
                onUnavailable(error.message)
            }
        }
        ad.show(activity, object : OnUserEarnedRewardListener {
            override fun onUserEarnedReward(
                rewardItem: com.google.android.libraries.ads.mobile.sdk.rewarded.RewardItem
            ) {
                rewardEarned = true
                onReward(rewardItem.amount, rewardItem.type)
            }
        })
    }
}
