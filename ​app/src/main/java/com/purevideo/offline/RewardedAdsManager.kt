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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads and presents the optional cloud-processing reward ad.
 *
 * Call loadAfterConsent() only after the user has explicitly chosen cloud
 * processing and consented to upload. Debug builds always use Google's test
 * rewarded unit. A reward callback is not, by itself, authorization to upload:
 * the caller must still check consent and the cloud backend must validate its
 * own job authorization.
 */
object RewardedAdsManager {
    private const val TAG = "PureVideoRewardedAds"

    private val initializationStarted = AtomicBoolean(false)
    @Volatile private var initialized = false
    @Volatile private var rewardedAd: RewardedAd? = null

    /**
     * Initializes GMA Next-Gen and loads one rewarded ad after explicit consent.
     * SDK initialization runs on a background thread as required by Google.
     */
    fun loadAfterConsent(
        context: Context,
        onLoaded: () -> Unit,
        onFailed: (String) -> Unit
    ) {
        val appContext = context.applicationContext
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

        // Avoid starting multiple SDK initialization calls concurrently.
        if (initializationStarted.compareAndSet(false, true)) {
            Thread {
                try {
                    MobileAds.initialize(
                        appContext,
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
            // Initialization is already in progress; retry once it completes.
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

    /**
     * Shows the loaded ad. onReward is called only from Google's earned-reward
     * callback; closing or skipping the ad never grants the reward.
     */
    fun show(
        activity: Activity,
        onReward: (amount: Int, rewardType: String) -> Unit,
        onUnavailable: (String) -> Unit
    ) {
        val ad = rewardedAd
        if (ad == null) {
            onUnavailable("إعلان المكافأة غير جاهز. أعيدي المحاولة لاحقًا.")
            return
        }

        rewardedAd = null
        ad.adEventCallback = object : RewardedAdEventCallback {
            override fun onAdDismissedFullScreenContent() {
                // A dismissed ad is not necessarily a rewarded ad.
            }

            override fun onAdFailedToShowFullScreenContent(error: FullScreenContentError) {
                Log.w(TAG, "Rewarded ad failed to show: ${error.message}")
                onUnavailable(error.message)
            }
        }

        ad.show(
            activity,
            object : OnUserEarnedRewardListener {
                override fun onUserEarnedReward(rewardItem: com.google.android.libraries.ads.mobile.sdk.rewarded.RewardItem) {
                    onReward(rewardItem.amount, rewardItem.type)
                }
            }
        )
    }
}
