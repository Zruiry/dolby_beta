/**
 * 本地会员数据改写工具
 *
 * 负责在接口响应层面把当前账号的会员身份改写为黑胶SVIP最高等级（V7）：
 * - 我的页头部接口：headerInfo.logVipType 与 privilege
 * - 会员身份接口：music-vip-membership/{client,front}/vip/info 的 data
 * - 侧边栏会员卡投放接口：移除运营投放卡片，回退到本地SVIP兜底卡片
 * - 侧边栏旧版账号卡接口：兜底改写 mainTitle/subTitle/buttonTitle
 *
 * 接口路径特征均来自 9.6.43 实测，见 AGENTS.md。
 */
package com.raincat.dolby_beta.helper

import com.raincat.dolby_beta.utils.LogUtils
import org.json.JSONArray
import org.json.JSONObject

object LocalVipHelper {

    private const val TAG = "LocalVipHook"

    /** 黑胶SVIP类型码（与 UserPrivilege.isRedPlus / RN VIP_TYPE.SVIP 一致） */
    private const val VIP_CODE_SVIP = 300

    /** 黑胶VIP类型码 */
    private const val VIP_CODE_BLACK = 100

    /** 音乐包类型码 */
    private const val VIP_CODE_MUSIC_PACKAGE = 220

    /** 黑胶最高等级（V7 / 柒） */
    private const val MAX_VIP_LEVEL = 7

    /** 本地会员有效期：10年 */
    private const val VIP_EXPIRE_DURATION_MS = 10L * 365 * 24 * 60 * 60 * 1000

    /** 侧边栏会员卡投放位置（主副标题/按钮） */
    private const val POSITION_VIP_CARD = "118"

    /** 侧边栏会员卡底部引导条投放位置 */
    private const val POSITION_VIP_GUIDE = "122"

    /** 我的页头部接口路径后缀 */
    private const val PATH_MINE_HEADER = "/mine/rn/header/info/get"

    /** 侧边栏会员卡投放接口路径后缀 */
    private const val PATH_DELIVERY_BATCH = "/delivery/batch-deliver"

    /** 旧版侧边栏账号卡接口路径后缀 */
    private const val PATH_ACCOUNT_PAGE = "/vipnewcenter/app/resource/newaccountpage"

    /** 我的页会员图标实验接口路径后缀 */
    private const val PATH_VIP_ICON_INFO = "/resniche/mypage/vip/icon/info/get"

    /** 跨端投放位置资源接口路径片段 */
    private const val PATH_LINK_POSITION = "/link/position/show/resource"

    /** 场景投放资源接口路径片段 */
    private const val PATH_LINK_SCENE = "/link/scene/show/resource"

    @JvmStatic
    fun isEnabled(): Boolean {
        return try {
            SettingHelper.getInstance().isEnable(SettingHelper.beauty_vip_key)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 判断是否为需要改写的本地会员接口响应
     */
    @JvmStatic
    fun isVipResponsePath(path: String): Boolean {
        return path.endsWith("/music-vip-membership/client/vip/info")
                || path.endsWith("/music-vip-membership/front/vip/info")
                || path.endsWith(PATH_MINE_HEADER)
                || path.endsWith(PATH_DELIVERY_BATCH)
                || path.endsWith(PATH_ACCOUNT_PAGE)
                || path.endsWith(PATH_VIP_ICON_INFO)
                || path.contains(PATH_LINK_POSITION)
                || path.contains(PATH_LINK_SCENE)
    }

    /**
     * 改写接口响应，无需修改或解析失败时返回 null
     */
    @JvmStatic
    fun modifyResponse(path: String, original: String): String? {
        try {
            if (!isEnabled()) return null
            val root = JSONObject(original)
            var modified = false

            when {
                path.endsWith("/music-vip-membership/client/vip/info")
                        || path.endsWith("/music-vip-membership/front/vip/info") -> {
                    val data = root.optJSONObject("data") ?: return null
                    rewritePrivilege(data)
                    modified = true
                }
                path.endsWith(PATH_MINE_HEADER) -> {
                    val data = root.optJSONObject("data") ?: return null
                    val headerInfo = data.optJSONObject("headerInfo")
                    if (headerInfo != null) {
                        // RN 金色昵称依据 logVipType == "300" 判断 SVIP
                        headerInfo.put("logVipType", VIP_CODE_SVIP)
                        modified = true
                    }
                    val privilege = data.optJSONObject("privilege")
                    if (privilege != null) {
                        rewritePrivilege(privilege)
                        modified = true
                        LogUtils.i("$TAG: header改写后 logVip=${headerInfo?.opt("logVipType")} redVipLevel=${privilege.opt("redVipLevel")} redplusVipLevel=${privilege.optJSONObject("redplus")?.opt("vipLevel")}")
                    }
                }
                path.endsWith(PATH_DELIVERY_BATCH) -> {
                    val data = root.optJSONObject("data") ?: return null
                    // 移除运营投放的过期/续费卡片，让 RN 侧走本地 SVIP 兜底卡片
                    if (data.has(POSITION_VIP_CARD)) {
                        data.remove(POSITION_VIP_CARD)
                        modified = true
                    }
                    // 移除“限时福利¥1.8享会员歌曲”引导条，避免与 SVIP 身份冲突
                    if (data.has(POSITION_VIP_GUIDE)) {
                        data.remove(POSITION_VIP_GUIDE)
                        modified = true
                    }
                }
                path.endsWith(PATH_ACCOUNT_PAGE) -> {
                    val data = root.optJSONObject("data") ?: return null
                    rewriteSideBarAccount(data)
                    modified = true
                }
                path.endsWith(PATH_VIP_ICON_INFO) -> {
                    val data = root.optJSONObject("data") ?: return null
                    // 清除自动化运营图标投放，确保按会员等级渲染 SVIP 图标
                    if (data.has("vipIconDelivery") && !data.isNull("vipIconDelivery")) {
                        data.put("vipIconDelivery", JSONObject.NULL)
                        modified = true
                    }
                    // 清除非会员开通按钮（如“1.8元开通VIP”），否则 RN 会用该按钮替换会员图标
                    if (data.has("nonVipButton") && !data.isNull("nonVipButton")) {
                        data.put("nonVipButton", JSONObject.NULL)
                        modified = true
                    }
                }
                path.contains(PATH_LINK_POSITION) || path.contains(PATH_LINK_SCENE) -> {
                    if (stripVipGuideResource(root)) {
                        modified = true
                    }
                }
            }

            if (modified) {
                LogUtils.i("$TAG: 已改写本地会员响应 path=$path")
                return root.toString()
            }
        } catch (e: Exception) {
            LogUtils.w("$TAG: 改写本地会员响应失败 path=$path - ${e.message}")
        }
        return null
    }

    /**
     * 将权限 JSON 改写为黑胶SVIP最高等级
     */
    @JvmStatic
    fun rewritePrivilege(privilege: JSONObject) {
        val now = System.currentTimeMillis()
        val expireTime = now + VIP_EXPIRE_DURATION_MS
        privilege.put("now", now)
        privilege.put("redVipLevel", MAX_VIP_LEVEL)
        privilege.put("redVipAnnualCount", 1)

        // 黑胶VIP
        val associator = privilege.optJSONObject("associator") ?: JSONObject()
        fillRights(associator, VIP_CODE_BLACK, expireTime)
        privilege.put("associator", associator)

        // 音乐包
        val musicPackage = privilege.optJSONObject("musicPackage") ?: JSONObject()
        fillRights(musicPackage, VIP_CODE_MUSIC_PACKAGE, expireTime)
        privilege.put("musicPackage", musicPackage)

        // 黑胶SVIP（最高等级）
        val redPlus = privilege.optJSONObject("redplus") ?: JSONObject()
        fillRights(redPlus, VIP_CODE_SVIP, expireTime)
        privilege.put("redplus", redPlus)
    }

    /**
     * 写入单个会员权限对象的字段
     * 原生 UserPrivilege 解析字段为 isSign/isSignIap，RN 页面使用 sign/signIap，两套字段都写入
     */
    private fun fillRights(rights: JSONObject, vipCode: Int, expireTime: Long) {
        rights.put("vipCode", vipCode)
        rights.put("expireTime", expireTime)
        rights.put("vipLevel", MAX_VIP_LEVEL)
        rights.put("isSign", false)
        rights.put("isSignIap", false)
        rights.put("isSignDeduct", false)
        rights.put("isSignIapDeduct", false)
        rights.put("sign", false)
        rights.put("signIap", false)
        rights.put("signDeduct", false)
        rights.put("signIapDeduct", false)
    }

    /**
     * 清洗播放 URL 响应中的试听/免费听字段，让客户端按完整可播放的 VIP 歌曲处理
     *
     * 服务端对 VIP 歌曲返回 fee>0、freeTrialInfo、freeTrialPrivilege(resConsumable=true) 等，
     * 播放页据此显示“正在试听”横幅并进入免费听兜底流程。
     * 需移除试听字段并清除付费标志，返回是否发生了修改。
     */
    @JvmStatic
    fun sanitizeSongUrlInfo(songObj: JSONObject): Boolean {
        var modified = false
        if (songObj.optInt("fee", 0) != 0) {
            songObj.put("fee", 0)
            modified = true
        }
        if (songObj.optInt("flag", 0) != 0) {
            songObj.put("flag", 0)
            modified = true
        }
        if (songObj.optInt("payed", 0) != 0) {
            songObj.put("payed", 0)
            modified = true
        }
        for (key in arrayOf("freeTrialInfo", "freeTrialPrivilege", "freeTimeTrialPrivilege")) {
            if (songObj.has(key)) {
                songObj.remove(key)
                modified = true
            }
        }
        return modified
    }

    /**
     * 过滤跨端/场景投放资源中的试听、免费听引导（本地会员下不应再展示）
     * - 播放页 hints 中的 player_bottom_toast（“正在试听 VIP¥1.8畅听整月”浮层）
     * - 我的页 mini bar 的 minibar_guide_info（“免费听时长已耗尽”横幅，freeListen 频道）
     */
    private fun stripVipGuideResource(root: JSONObject): Boolean {
        val data = root.optJSONObject("data") ?: return false
        var modified = false

        val hints = data.optJSONArray("hints")
        if (hints != null) {
            val kept = JSONArray()
            var removed = false
            for (i in 0 until hints.length()) {
                val hint = hints.optJSONObject(i) ?: continue
                if (isTrialHint(hint) || isPlayerIncentiveAdHint(hint)) {
                    removed = true
                } else {
                    kept.put(hint)
                }
            }
            if (removed) {
                data.put("hints", kept)
                modified = true
            }
        }

        val cpr = data.optJSONObject("crossPlatformResource")
        if (cpr != null && isTrialPlatformResource(cpr)) {
            data.put("crossPlatformResource", JSONObject.NULL)
            modified = true
        }
        return modified
    }

    /**
     * 判断场景提示是否为试听/免费听引导
     */
    private fun isTrialHint(hint: JSONObject): Boolean {
        val code = hint.optString("code")
        if (code.contains("player_bottom_toast") || code.contains("tsBubbleGuideNewStyleChannel")) {
            return true
        }
        val data = hint.optJSONObject("data") ?: return false
        val extra = data.optJSONObject("extra") ?: return false
        if (extra.optString("positionCode") == "player_bottom_toast") return true
        val channel = extra.optString("channelCode")
        if (channel.contains("tsBubbleGuideNewStyleChannel")) return true
        return isTrialPromoText(extra.optString("title"), extra.optString("actionTitle"), channel)
    }

    /**
     * 判断 hint 是否为播放页激励视频广告入口（看广告领免费听时长）
     *
     * 实测 9.6.48：/eapi/link/scene/show/resource/scene-code/player 的 data.hints 中
     * - code = player@player_top_right_rcmd_toast@playerIncentiveAdViewChannel
     * - template.extra.viewType = PlayerIncentiveAdView
     * - data.extra.channelCode = playerIncentiveAdViewChannel
     * - data.extra.generalizedObject.uiData = {title: 续时长, actionUrl: orpheus://nm/motivationAd/show?...}
     * 移除后播放页右上角「续时长」入口消失，也就不会再拉起激励视频广告
     */
    private fun isPlayerIncentiveAdHint(hint: JSONObject): Boolean {
        val code = hint.optString("code")
        if (code.contains("IncentiveAd")) return true
        val templateExtra = hint.optJSONObject("template")?.optJSONObject("extra")
        if (templateExtra != null && templateExtra.optString("viewType").contains("IncentiveAd")) {
            return true
        }
        val extra = hint.optJSONObject("data")?.optJSONObject("extra") ?: return false
        if (extra.optString("channelCode").contains("IncentiveAd")) return true
        val actionUrl = extra.optJSONObject("generalizedObject")
            ?.optJSONObject("uiData")
            ?.optString("actionUrl")
        return actionUrl != null && actionUrl.contains("motivationAd")
    }

    /**
     * 判断跨端投放资源是否为试听/免费听引导
     */
    private fun isTrialPlatformResource(cpr: JSONObject): Boolean {
        if (cpr.optString("positionCode") == "minibar_guide_info") {
            val text = cpr.toString()
            if (text.contains("freeListen", ignoreCase = true) ||
                text.contains("ExpiredVip", ignoreCase = true) ||
                isTrialPromoText(text)
            ) {
                return true
            }
        }
        return isTrialPromoText(cpr.toString())
    }

    /**
     * 判断给定文本是否属于试听/免费听/畅听引导文案
     */
    private fun isTrialPromoText(vararg values: String?): Boolean {
        for (value in values) {
            if (value.isNullOrEmpty()) continue
            if (value.contains("试听") || value.contains("免费听") || value.contains("畅听") ||
                value.contains("时长已耗尽") || value.contains("tsBubbleGuideNewStyleChannel") ||
                value.contains("freeListen", ignoreCase = true) ||
                value.contains("ExpiredVip", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * 改写旧版侧边栏账号卡数据（当前 9.6.43 侧边栏已走 RN 新卡片，此处做兼容兜底）
     */
    private fun rewriteSideBarAccount(data: JSONObject) {
        val mainTitle = data.optJSONObject("mainTitle")
        if (mainTitle != null) {
            mainTitle.put("vipCurrLevel", MAX_VIP_LEVEL.toLong())
            mainTitle.put("nextLevel", MAX_VIP_LEVEL.toLong())
            mainTitle.put("reachMaxLevel", true)
            mainTitle.put("expireVip", false)
            mainTitle.put("subPercent", 100L)
            mainTitle.put("currScore", 999999L)
        }
        val subTitle = data.optJSONObject("subTitle")
        if (subTitle != null) {
            subTitle.put("carousels", JSONArray().put("尊享超30项黑胶SVIP特权"))
            subTitle.put("hasRedot", false)
            subTitle.put("carouselKey", "")
        }
        val buttonTitle = data.optJSONObject("buttonTitle")
        if (buttonTitle != null) {
            buttonTitle.put("title", "会员中心")
        }
    }
}
