/**
 * 本地会员Hook
 *
 * 功能：
 * 1. Hook UserPrivilege.fromJson，把当前账号的会员数据改写为黑胶SVIP最高等级
 * 2. Hook ResourcePrivilege / SongPrivilege 的权限getter，解锁部分本地会员权益
 *    （最高音质等级、免费状态、分享/评论/订阅权限等）
 *
 * 开关：美化设置 -> 本地会员（beauty_vip_key，默认启用）
 * 所有Hook内部实时判断开关，关闭后恢复原始逻辑；解析失败只降级不抛出。
 */
package com.raincat.dolby_beta.hook

import android.content.Context
import com.raincat.dolby_beta.helper.LocalVipHelper
import com.raincat.dolby_beta.hook.common.HookKit
import com.raincat.dolby_beta.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier

class LocalVipHook(
    private val module: XposedModule,
    private val context: Context
) {
    companion object {
        private const val TAG = "LocalVipHook"

        /**
         * 最高音质等级（vivid=5999000，高于超清母带 jymaster 4999000，
         * 用于解除本地会员的音质上限，与 xf2.b 音质等级映射保持一致）
         */
        private const val MAX_QUALITY_LEVEL = 5999000

        /** 最高音质等级对应的字符串标识 */
        private const val MAX_QUALITY_STR = "vivid"

        /**
         * 需要从 SongPrivilege.flag 中清除的限制位：
         * NO_COPRYRIGHT(128)、PRE_SELL(512)、AUDITION(1024)、CAN_DOWNLOAD_CANNOT_PLAY(2048)
         */
        private const val FLAG_CLEAR_RESTRICTION_MASK = 128 or 512 or 1024 or 2048

        /**
         * 需要写入的最高品质标志位：
         * HI_RES(4096)、DOLBY_PLAY(16384)、DOLBY_DOWNLOAD(32768)、
         * JY_MASTER_PLAY(65536)、JY_EFFECT_PLAY(131072)、IMMERSIVE(262144)、VIVID(2097152)
         */
        private const val FLAG_QUALITY_MASK =
            4096 or 16384 or 32768 or 65536 or 131072 or 262144 or 2097152
    }

    init {
        try {
            HookKit.init(module, context)
            hookUserPrivilegeFromJson()
            hookUserPrivilegeLogVipType()
            hookResourcePrivilege()
            hookSongPrivilege()
            hookSongUrlInfo()
            hookSimpleMusicInfo()
            hookFreeTrialPrivilege()
            LogUtils.i("$TAG: 初始化完成")
        } catch (e: Throwable) {
            LogUtils.e("$TAG: 初始化失败 - ${e.message}")
        }
    }

    /**
     * Hook UserPrivilege.fromJson(JSONObject)
     * 原生会员权限解析入口，改写 data 后由原始方法解析，保证所有原生会员判断生效
     */
    private fun hookUserPrivilegeFromJson() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.meta.virtual.UserPrivilege") ?: run {
            LogUtils.w("$TAG: 未找到UserPrivilege类")
            return
        }
        val method = clazz.declaredMethods.firstOrNull { m ->
            m.name == "fromJson" &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == JSONObject::class.java &&
                Modifier.isStatic(m.modifiers)
        } ?: run {
            LogUtils.w("$TAG: 未找到UserPrivilege.fromJson(JSONObject)")
            return
        }
        method.isAccessible = true
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                try {
                    if (LocalVipHelper.isEnabled()) {
                        val obj = chain.getArg(0) as? JSONObject
                        if (obj != null && obj.optInt("code") == 200) {
                            val data = obj.optJSONObject("data")
                            if (data != null && data.optLong("userId", 0L) > 0L) {
                                LocalVipHelper.rewritePrivilege(data)
                                LogUtils.i("$TAG: fromJson改写后 redplus=${data.optJSONObject("redplus")} redVipLevel=${data.opt("redVipLevel")}")
                            }
                        }
                    }
                } catch (e: Throwable) {
                    LogUtils.w("$TAG: 改写UserPrivilege数据失败 - ${e.message}")
                }
                return chain.proceed()
            }
        })
        LogUtils.i("$TAG: hook UserPrivilege.fromJson 成功")
    }

    /**
     * Hook UserPrivilege.getSPLogVipType(UserPrivilege)，确保原生侧读取到的会员类型码恒为 SVIP(300)
     * 仅对已登录用户（userId > 0）生效，避免影响游客态
     */
    private fun hookUserPrivilegeLogVipType() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.meta.virtual.UserPrivilege") ?: return
        val method = clazz.declaredMethods.firstOrNull { m ->
            m.name == "getSPLogVipType" &&
                Modifier.isStatic(m.modifiers) &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == clazz &&
                m.returnType == String::class.java
        } ?: run {
            LogUtils.w("$TAG: 未找到UserPrivilege.getSPLogVipType")
            return
        }
        method.isAccessible = true
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                try {
                    if (LocalVipHelper.isEnabled()) {
                        val privilege = chain.getArg(0)
                        val userId = callNoArg(privilege, "getUserId") as? Long ?: 0L
                        if (userId > 0L) return "300"
                    }
                } catch (_: Throwable) {
                }
                return chain.proceed()
            }
        })
        LogUtils.i("$TAG: hook UserPrivilege.getSPLogVipType 成功")
    }

    /**
     * Hook ResourcePrivilege 权限getter，解锁本地会员的音质/下载/评论等权益
     */
    private fun hookResourcePrivilege() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.meta.virtual.ResourcePrivilege") ?: run {
            LogUtils.w("$TAG: 未找到ResourcePrivilege类")
            return
        }
        var hooked = 0
        hooked += hookReturnInt(clazz, "getPlayMaxLevel", MAX_QUALITY_LEVEL)
        hooked += hookReturnInt(clazz, "getDownMaxLevel", MAX_QUALITY_LEVEL)
        hooked += hookReturnString(clazz, "getPlayMaxLevelStr", MAX_QUALITY_STR)
        hooked += hookReturnString(clazz, "getDownMaxLevelStr", MAX_QUALITY_STR)
        hooked += hookReturnInt(clazz, "getFee", 0)
        hooked += hookReturnInt(clazz, "getPayed", 0)
        hooked += hookReturnInt(clazz, "getCommentPriv", 1)
        hooked += hookReturnBool(clazz, "isVipFee", false)
        hooked += hookReturnBool(clazz, "isCommonVipFee", false)
        hooked += hookReturnBool(clazz, "isTSVipFee", false)
        hooked += hookReturnBool(clazz, "isMusicFee", false)
        hooked += hookReturnBool(clazz, "isAlbumFee", false)
        hooked += hookReturnBool(clazz, "isAlbumVipPay", false)
        hooked += hookReturnBool(clazz, "isVipFeeButNotQQ", false)
        hooked += hookReturnBool(clazz, "isFreeMusic", true)
        hooked += hookReturnBool(clazz, "canCmt", true)
        hooked += hookReturnBool(clazz, "canBuySingleSong", false)
        hooked += hookReturnBool(clazz, "isCheckLimitFreeSqHiresAudioQuality", false)
        hooked += hookReturnBool(clazz, "isEncrptHighQualitybyPayMusic", false)
        hooked += hookFeeOverloadFalse(clazz)
        hooked += hookCloudPreserveFlag(clazz, "getFlag")
        LogUtils.i("$TAG: ResourcePrivilege hook完成 count=$hooked")
    }

    /**
     * Hook SongPrivilege 权限getter，解锁本地会员的歌曲播放/下载/分享/订阅等权益
     */
    private fun hookSongPrivilege() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.meta.virtual.SongPrivilege") ?: run {
            LogUtils.w("$TAG: 未找到SongPrivilege类")
            return
        }
        var hooked = 0
        // 音质上限
        hooked += hookReturnInt(clazz, "getFreeLevel", MAX_QUALITY_LEVEL)
        hooked += hookReturnInt(clazz, "getPlayMaxbr", MAX_QUALITY_LEVEL)
        hooked += hookReturnInt(clazz, "getDownloadMaxbr", MAX_QUALITY_LEVEL)
        hooked += hookReturnInt(clazz, "getMaxbr", MAX_QUALITY_LEVEL)
        hooked += hookReturnInt(clazz, "getOriginMaxbr", MAX_QUALITY_LEVEL)
        hooked += hookReturnInt(clazz, "getOriginPlayMaxbr", MAX_QUALITY_LEVEL)
        hooked += hookReturnString(clazz, "getFreeLevelStr", MAX_QUALITY_STR)
        hooked += hookReturnString(clazz, "getPlayMaxBrLevel", MAX_QUALITY_STR)
        hooked += hookReturnString(clazz, "getDownloadMaxBrLevel", MAX_QUALITY_STR)
        hooked += hookReturnString(clazz, "getMaxBrLevel", MAX_QUALITY_STR)
        // 购买/付费/下载限制
        hooked += hookReturnInt(clazz, "getPayed", 0)
        hooked += hookReturnInt(clazz, "getBanDownload", 0)
        hooked += hookReturnInt(clazz, "getOfflinestatus", 0)
        // 社交权限
        hooked += hookReturnInt(clazz, "getSharePriv", 1)
        hooked += hookReturnInt(clazz, "getSubPriv", 1)
        hooked += hookReturnBool(clazz, "canShare", true)
        hooked += hookReturnBool(clazz, "canSub", true)
        // 版权/试听限制解除
        hooked += hookReturnBool(clazz, "hasCopyRight", true)
        hooked += hookReturnBool(clazz, "needAuditionSong", false)
        hooked += hookReturnBool(clazz, "isAuditionSong", false)
        hooked += hookReturnBool(clazz, "isNoCopryright", false)
        hooked += hookReturnBool(clazz, "isAlmostNoCopryright", false)
        hooked += hookReturnBool(clazz, "isOffLine", false)
        hooked += hookReturnBool(clazz, "isPlayNeedDownloadMusic", false)
        hooked += hookReturnBool(clazz, "isPreSellSong", false)
        hooked += hookReturnBool(clazz, "isUnknownPrivilege", false)
        // 高音质权益解锁
        hooked += hookReturnBool(clazz, "hasSQ", true)
        hooked += hookReturnBool(clazz, "hasHires", true)
        hooked += hookReturnBool(clazz, "hasDolby", true)
        hooked += hookReturnBool(clazz, "hasVivid", true)
        hooked += hookReturnBool(clazz, "hasImmersive", true)
        hooked += hookReturnBool(clazz, "hasJyEffect", true)
        hooked += hookReturnBool(clazz, "hasJyMaster", true)
        // 试听权限：直接返回 null，避免 SimpleMusicInfo 从 freeTrialPrivilege 复制试听标志
        hooked += hookReturnNull(clazz, "getFreeTrialPrivilege")
        LogUtils.i("$TAG: SongPrivilege hook完成 count=$hooked")
    }

    /**
     * Hook SongUrlInfo：播放 URL 响应解析出的试听状态一律视为非试听
     */
    private fun hookSongUrlInfo() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.meta.virtual.SongUrlInfo") ?: run {
            LogUtils.w("$TAG: 未找到SongUrlInfo类")
            return
        }
        var hooked = 0
        hooked += hookReturnNull(clazz, "getFreeTrialInfo")
        hooked += hookReturnNull(clazz, "getFreeTrialPrivilege")
        hooked += hookReturnNull(clazz, "getFreeTimeTrialPrivilege")
        hooked += hookReturnBool(clazz, "isAuditionSong", false)
        LogUtils.i("$TAG: SongUrlInfo hook完成 count=$hooked")
    }

    /**
     * Hook SimpleMusicInfo：清除从 SongPrivilege 复制的试听/免费听标志
     */
    private fun hookSimpleMusicInfo() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.meta.virtual.SimpleMusicInfo") ?: run {
            LogUtils.w("$TAG: 未找到SimpleMusicInfo类")
            return
        }
        var hooked = 0
        hooked += hookReturnBool(clazz, "isFullTrialResConsumable", false)
        hooked += hookReturnBool(clazz, "isFullTrialUserConsumable", false)
        hooked += hookReturnBool(clazz, "isFullTrialSong", false)
        hooked += hookReturnBool(clazz, "needAuditionSong", false)
        hooked += hookReturnNull(clazz, "getFullTrialLimitFreeTag")
        LogUtils.i("$TAG: SimpleMusicInfo hook完成 count=$hooked")
    }

    /**
     * Hook FreeTrialPrivilege / FreeTimeTrialPrivilege：即使对象被保留，也不判定为可试听
     */
    private fun hookFreeTrialPrivilege() {
        var hooked = 0
        HookKit.findClass("com.netease.cloudmusic.meta.virtual.freetrial.FreeTrialPrivilege")?.let { clazz ->
            // 该方法在字节码中为 isResConsumable/isUserConsumable（jadx 按 getter 重命名）
            hooked += hookReturnBool(clazz, "isResConsumable", false)
            hooked += hookReturnBool(clazz, "isUserConsumable", false)
        }
        HookKit.findClass("com.netease.cloudmusic.meta.virtual.freetrial.FreeTimeTrialPrivilege")?.let { clazz ->
            hooked += hookReturnBool(clazz, "isResConsumable", false)
            hooked += hookReturnBool(clazz, "isUserConsumable", false)
            hooked += hookReturnBool(clazz, "isRemainFreeAndInRemainTime", false)
        }
        LogUtils.i("$TAG: FreeTrialPrivilege hook完成 count=$hooked")
    }

    /**
     * Hook 无参 int 返回方法：开关开启时返回固定值，否则执行原方法
     */
    private fun hookReturnInt(clazz: Class<*>, methodName: String, value: Int): Int {
        val method = findNoArgMethod(clazz, methodName, Int::class.javaPrimitiveType) ?: run {
            LogUtils.w("$TAG: 未找到 ${clazz.simpleName}.$methodName():Int")
            return 0
        }
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (LocalVipHelper.isEnabled()) value else chain.proceed()
            }
        })
        return 1
    }

    /**
     * Hook 无参 boolean 返回方法：开关开启时返回固定值，否则执行原方法
     */
    private fun hookReturnBool(clazz: Class<*>, methodName: String, value: Boolean): Int {
        val method = findNoArgMethod(clazz, methodName, Boolean::class.javaPrimitiveType) ?: run {
            LogUtils.w("$TAG: 未找到 ${clazz.simpleName}.$methodName():Boolean")
            return 0
        }
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (LocalVipHelper.isEnabled()) value else chain.proceed()
            }
        })
        return 1
    }

    /**
     * Hook 无参 String 返回方法：开关开启时返回固定值，否则执行原方法
     */
    private fun hookReturnString(clazz: Class<*>, methodName: String, value: String): Int {
        val method = findNoArgMethod(clazz, methodName, String::class.java) ?: run {
            LogUtils.w("$TAG: 未找到 ${clazz.simpleName}.$methodName():String")
            return 0
        }
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (LocalVipHelper.isEnabled()) value else chain.proceed()
            }
        })
        return 1
    }

    /**
     * Hook 无参方法：开关开启时返回 null，否则执行原方法（按方法名匹配，不限定返回类型）
     */
    private fun hookReturnNull(clazz: Class<*>, methodName: String): Int {
        val method = findNoArgAnyReturnMethod(clazz, methodName) ?: run {
            LogUtils.w("$TAG: 未找到 ${clazz.simpleName}.$methodName()")
            return 0
        }
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (LocalVipHelper.isEnabled()) null else chain.proceed()
            }
        })
        return 1
    }

    /**
     * 查找无参实例方法（不限定返回类型，用于对象/null 返回场景）
     */
    private fun findNoArgAnyReturnMethod(clazz: Class<*>, methodName: String): Method? {
        return clazz.declaredMethods.firstOrNull { m ->
            m.name == methodName &&
                !Modifier.isStatic(m.modifiers) &&
                m.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }
    }

    /**
     * Hook isFee(int):Boolean，开关开启时始终返回 false（表示不涉及付费）
     */
    private fun hookFeeOverloadFalse(clazz: Class<*>): Int {
        val method = clazz.declaredMethods.firstOrNull { m ->
            m.name == "isFee" &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                m.returnType == Boolean::class.javaPrimitiveType
        } ?: run {
            LogUtils.w("$TAG: 未找到 ${clazz.simpleName}.isFee(int):Boolean")
            return 0
        }
        method.isAccessible = true
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (LocalVipHelper.isEnabled()) false else chain.proceed()
            }
        })
        return 1
    }

    /**
     * Hook getFlag：清除无版权/试听/预售/只可下载不可播放等限制位，
     * 并写入高音质权益标志位，同时保留云盘歌曲等原始标志位
     */
    private fun hookCloudPreserveFlag(clazz: Class<*>, methodName: String): Int {
        val method = findNoArgMethod(clazz, methodName, Int::class.javaPrimitiveType) ?: run {
            LogUtils.w("$TAG: 未找到 ${clazz.simpleName}.$methodName():Int")
            return 0
        }
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (!LocalVipHelper.isEnabled()) return chain.proceed()
                val original = chain.proceed() as? Int ?: 0
                return (original and FLAG_CLEAR_RESTRICTION_MASK.inv()) or FLAG_QUALITY_MASK
            }
        })
        return 1
    }

    /**
     * 查找无参方法（按返回类型精确匹配）
     */
    private fun findNoArgMethod(clazz: Class<*>, methodName: String, returnType: Class<*>?): Method? {
        return clazz.declaredMethods.firstOrNull { m ->
            m.name == methodName &&
                !Modifier.isStatic(m.modifiers) &&
                m.parameterTypes.isEmpty() &&
                m.returnType == returnType
        }?.apply { isAccessible = true }
    }

    /**
     * 反射调用无参方法（仅用于 hook 回调内少量取值）
     */
    private fun callNoArg(obj: Any?, methodName: String): Any? {
        if (obj == null) return null
        var clazz: Class<*>? = obj.javaClass
        while (clazz != null) {
            try {
                val m = clazz.getDeclaredMethod(methodName)
                m.isAccessible = true
                return m.invoke(obj)
            } catch (_: NoSuchMethodException) {
                clazz = clazz.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }
}
