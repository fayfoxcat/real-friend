package com.realcheck.wechat.checker

enum class CheckStatus(val label: String) {
    NORMAL("未被删除"),
    DELETED("已被单删"),
    ABNORMAL("关系异常/疑似拉黑或限制"),
    SKIPPED("已跳过"),
    ERROR("检测失败")
}

data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = maxOf(0, right - left)
    val height: Int get() = maxOf(0, bottom - top)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

data class UiElement(
    val text: String,
    val bounds: UiBounds
) {
    val centerX: Int get() = bounds.centerX
    val centerY: Int get() = bounds.centerY
    val width: Int get() = bounds.width
    val height: Int get() = bounds.height
}

data class ScreenSnapshot(
    val elements: List<UiElement>,
    val isSecureOrBlack: Boolean = false,
    val meanLuma: Float = 255f,
    val width: Int = 0,
    val height: Int = 0,
    val captureNote: String = ""
)

data class FriendIdentity(
    val displayName: String,
    val wechatId: String = "",
    val nickname: String = ""
) {
    val friendId: String
        get() = when {
            wechatId.isNotEmpty() -> "$displayName (微信号: $wechatId)"
            nickname.isNotEmpty() && nickname != displayName -> "$displayName (昵称: $nickname)"
            else -> displayName
        }

    val uniqueKey: String
        get() = if (wechatId.isNotEmpty()) "wxid:$wechatId" else "name:$displayName"
}

data class CheckRecord(
    val friendId: String,
    val displayName: String,
    val wechatId: String,
    val status: String,
    val evidence: String,
    val checkedAt: String,
    val attempts: Int,
    val errorDetail: String = ""
)

data class CheckerConfig(
    val transferAmount: String = "0.01",
    val stepTimeoutSec: Double = 10.0,
    val resultWaitTimeoutSec: Double = 8.0,
    val pollIntervalMs: Long = 350L,
    val actionDelayMs: Long = 450L,
    val profileLoadDelayMs: Long = 1200L,
    val incomingCallWaitTimeoutSec: Double = 60.0,
    val maxRetries: Int = 2,
    val retryDelayMs: Long = 1200L,
    val betweenFriendsDelayMinMs: Long = 400L,
    val betweenFriendsDelayMaxMs: Long = 900L,
    val maxFriends: Int = 0,
    val resumeFromCheckpoint: Boolean = true,
    val scrollToTopOnStart: Boolean = true,
    val maxScrollPages: Int = 300,
    val scrollStartYRatio: Float = 0.70f,
    val scrollEndYRatio: Float = 0.42f,
    val scrollDurationMs: Int = 1150,
    val wechatPackage: String = "com.tencent.mm",
    val deletedKeywords: List<String> = listOf(
        "非好友",
        "你不是收款方好友",
        "不是收款方好友",
        "添加你为好友后才能发起转账",
        "不是对方好友"
    ),
    val passwordKeywords: List<String> = listOf(
        "请输入支付密码",
        "支付密码",
        "输入支付密码",
        "使用密码",
        "验证指纹",
        "指纹支付",
        "面容支付",
        "确认支付",
        "忘记密码"
    ),
    val abnormalKeywords: List<String> = listOf(
        "好友关系是否正常",
        "请确认你和他",
        "请确认你和她",
        "对方账号存在异常",
        "账号存在异常",
        "账号异常",
        "对方账户异常",
        "无法向对方转账",
        "存在风险",
        "拒收",
        "功能已被限制",
        "实名认证"
    ),
    val incomingCallKeywords: List<String> = listOf(
        "邀请你视频通话",
        "邀请你语音通话",
        "正在等待对方接受邀请"
    ),
    val skipNames: Set<String> = setOf(
        "搜索",
        "新的朋友",
        "仅聊天的朋友",
        "群聊",
        "标签",
        "标签与朋友权限",
        "朋友权限",
        "公众号",
        "服务号",
        "公众号、服务号和企业号",
        "企业微信联系人",
        "我的企业",
        "微信团队",
        "文件传输助手",
        "微信支付",
        "微信运动",
        "腾讯新闻",
        "微信游戏"
    ),
    val topActionKeywords: List<String> = listOf(
        "新的朋友",
        "仅聊天的朋友",
        "群聊",
        "标签与朋友权限",
        "标签",
        "公众号",
        "服务号",
        "企业微信联系人"
    ),
    val chatPlusButtonRatios: List<Pair<Float, Float>> = listOf(
        Pair(0.935f, 0.948f),
        Pair(0.935f, 0.920f),
        Pair(0.935f, 0.960f),
        Pair(0.935f, 0.895f)
    ),
    val chatPanelAnchorTexts: List<String> = listOf(
        "相册", "拍摄", "视频通话", "位置", "红包", "转账", "语音输入", "我的收藏"
    ),
    val transferPageKeywords: List<String> = listOf(
        "转账金额", "转账给", "添加转账说明"
    ),
    val dialogDismissTexts: List<String> = listOf(
        "知道了", "我知道了", "确定", "取消", "关闭"
    ),
    val passwordCancelLabels: List<String> = listOf(
        "关闭", "取消", "返回"
    )
) {
    fun validateAmount(): String {
        val trimmed = transferAmount.trim()
        require(Regex("""^\d+(\.\d{1,2})?$""").matches(trimmed)) {
            "转账金额格式非法：$transferAmount（示例：0.01）"
        }
        require(trimmed.toDouble() > 0.0) {
            "转账金额必须大于 0"
        }
        return trimmed
    }
}

data class NotificationProgress(
    val title: String,
    val text: String,
    val current: Int = 0,
    val total: Int = 0,
    val paused: Boolean = false,
    val etaText: String = ""
)

data class RuntimeSnapshotState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val statusText: String = "空闲待命",
    val etaText: String = "",
    val totalContactsCount: Int = 0,
    val totalCount: Int = 0,
    val normalCount: Int = 0,
    val deletedCount: Int = 0,
    val abnormalCount: Int = 0,
    val skippedCount: Int = 0,
    val errorCount: Int = 0,
    val deletedRecords: List<CheckRecord> = emptyList(),
    val recentLogs: List<String> = emptyList(),
    val outputDirPath: String = ""
)
