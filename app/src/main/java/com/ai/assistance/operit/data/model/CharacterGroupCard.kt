package com.ai.assistance.operit.data.model

/**
 * 群组角色卡成员配置
 */
data class GroupMemberConfig(
    val characterCardId: String,
    val orderIndex: Int = 0,
    /**
     * 管理员成员。群聊的发言调度默认由 ROLE_RESPONSE_PLANNER 模型决定，
     * 标记为管理员后改用这个成员自己的模型来规划谁发言，群主也可以直接 @ 它派单。
     *
     * 一个群最多一个管理员；[CharacterGroupCard] 的规范化逻辑会保证这一点。
     * Gson 反序列化时旧数据没有这个字段，默认 false，所以升级不会破坏已有群组。
     */
    val isAdmin: Boolean = false
)

/**
 * 群组角色卡
 */
data class CharacterGroupCard(
    val id: String,
    val name: String,
    val description: String = "",
    val members: List<GroupMemberConfig> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
