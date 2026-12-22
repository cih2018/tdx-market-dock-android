package com.tdx.marketdock.util

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat

/**
 * v34：权限自检——排查 vivo/国产 ROM 上「点击启动监测后窗口退回桌面」的根因。
 *
 * 背景：v33 已彻底删除代码层所有 startActivity / finish / moveTaskToBack，
 * 窗口退出不再是 App 主动行为，而是 ROM 层权限拦截：
 *   - 未开「自启动」→ 前台服务启动后 App 被切后台；
 *   - 未开「后台弹出界面」→ 从服务/通知拉起 Activity 被系统拒绝；
 *   - 未开「后台高耗电」→ 深度省电冻结进程。
 *
 * 能力边界（诚实告知）：
 *   - 通知权限、电池优化白名单：有标准 API，可精确读取；
 *   - 自启动：尝试用 AppOpsManager 反射读取，读不到返回 null（不猜）；
 *   - 后台弹出界面 / 关联启动：vivo 私有权限，无标准读取接口，只能给路径让用户手动确认。
 *
 * 本类只读权限状态、不申请权限、不 startActivity 跳转，避免重蹈 v32「去设置跳页」覆辙。
 */
data class PermItem(
    val name: String,
    val status: String,
    val ok: Boolean?,      // true=已开 false=未开 null=无法自动检测
    val path: String,
)

object PermissionDiag {

    /** 通知权限：Android 13+ 需 POST_NOTIFICATIONS，低版本恒为已开。 */
    fun notificationEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** 电池优化白名单：已加入（忽略优化）才不会被深度省电冻结。 */
    fun batteryOptIgnored(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * 自启动：尝试通过 AppOpsManager 读取 RUN_ANY_IN_BACKGROUND 状态。
     * 不同 ROM 常量名/行为差异大，读不到返回 null，绝不臆断。
     */
    fun selfStartStatus(context: Context): Boolean? {
        return try {
            val aom = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return null
            val uid = context.applicationInfo.uid
            val pkg = context.packageName
            val opName = try {
                val f = AppOpsManager::class.java.getField("OPSTR_RUN_ANY_IN_BACKGROUND")
                f.get(null) as? String
            } catch (_: Exception) {
                null
            } ?: return null
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                aom.unsafeCheckOpNoThrow(opName, uid, pkg)
            } else {
                @Suppress("DEPRECATION")
                aom.checkOpNoThrow(opName, uid, pkg)
            }
            when (mode) {
                AppOpsManager.MODE_ALLOWED -> true
                AppOpsManager.MODE_IGNORED -> false
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun checkAll(context: Context): List<PermItem> {
        val notif = notificationEnabled(context)
        val batt = batteryOptIgnored(context)
        val selfStart = selfStartStatus(context)
        return listOf(
            PermItem(
                "通知权限",
                if (notif) "已开启" else "未开启（预警通知可能不显示）",
                notif,
                "系统设置 → 应用 → 大盘共振预警 → 通知 → 允许",
            ),
            PermItem(
                "电池优化白名单",
                if (batt) "已加入（不会冻结）" else "未加入（息屏可能被冻结）",
                batt,
                "设置 → 电池 → 后台耗电管理 → 大盘共振预警 → 允许后台高耗电",
            ),
            PermItem(
                "自启动权限",
                when (selfStart) {
                    true -> "已开启"
                    false -> "未开启（前台服务启动后易被切后台）"
                    null -> "无法自动检测，请手动确认"
                },
                selfStart,
                "i管家 → 应用管理 → 权限管理 → 权限 → 自启动 → 开启「大盘共振预警」",
            ),
            PermItem(
                "后台弹出界面",
                "无法自动检测，请手动确认",
                null,
                "i管家 → 应用管理 → 权限管理 → 权限 → 后台弹出界面 → 允许「大盘共振预警」",
            ),
            PermItem(
                "关联启动",
                "无法自动检测，请手动确认",
                null,
                "i管家 → 应用管理 → 权限管理 → 权限 → 关联启动 → 允许",
            ),
        )
    }

    /** 生成诊断报告文本，供对话框直接展示（不含跳转，只给路径）。 */
    fun buildReportText(context: Context): String {
        val items = checkAll(context)
        val sb = StringBuilder()
        sb.append("【权限自检报告】\n")
        for (it in items) {
            val mark = when (it.ok) {
                true -> "✔"
                false -> "✘"
                null -> "?"
            }
            sb.append("$mark ${it.name}：${it.status}\n")
        }
        sb.append("\n【vivo / iQOO 开启路径】\n")
        var i = 1
        for (it in items) {
            sb.append("${i++}. ${it.name}：${it.path}\n")
        }
        sb.append("\n说明：✔已开 ✘未开 ?无法自动读取（vivo 私有权限，请手动确认）。\n")
        sb.append("若点击「启动监测」后界面退回桌面，重点检查「自启动」「后台弹出界面」「后台高耗电」三项。")
        return sb.toString()
    }
}
