package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.hongguo.VendorConstants

internal fun aston314EpisodeSources(api: HongGuoAppApi): List<EpisodeSource> = listOf(
    AppModelEpisodeSource("aston314-profile") { vid ->
        api.resolveMultiVideo(
            vid = vid,
            endpoint = "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1",
            scene = "player",
            userAgent = MODEL_USER_AGENT,
            deviceLevel = 1,
            parameters = DEVICE_PROFILE,
        )
    },
    AppModelEpisodeSource("aston314-video-tab") { vid ->
        api.resolveVideoTab(vid, "api5-normal-sinfonlineb.fqnovel.com", tabUserAgent, DEVICE_PROFILE)
    },
    AppModelEpisodeSource("aston314-video-tab-alt") { vid ->
        api.resolveVideoTab(vid, "api5-normal-hl.fqnovel.com", tabUserAgent, DEVICE_PROFILE)
    },
    AppModelEpisodeSource("aston314-single") { vid ->
        api.resolveSingleVideo(vid, "api5-normal-sinfonlineb.fqnovel.com")
    },
)

private val tabUserAgent = VendorConstants.VIDEO_UA.replace("/71332", "/73932")

private const val MODEL_USER_AGENT =
    "com.phoenix.read/73932 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"

private val DEVICE_PROFILE = mapOf(
    "_rticket" to "0", "channel" to "vivo_8662_64",
    "version_code" to "74332", "version_name" to "7.4.3.32",
    "manifest_version_code" to "74332", "update_version_code" to "74332", "pv_player" to "74332",
    "resolution" to "1920*1080", "dpi" to "280", "device_type" to "PGT-AN10",
    "device_brand" to "HONOR", "os_api" to "31", "os_version" to "12",
    "dragon_device_type" to "phone", "compliance_status" to "0",
    "need_personal_recommend" to "1", "player_so_load" to "1", "is_android_pad_screen" to "0",
)
