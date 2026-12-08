package com.ai.assistance.operit.data.model

/**
 * 群组角色卡成员配置
 *
 * 成员分为两种模型来源：
 *  - 未配置会员模型（[apiEndpoint] 与 [modelName] 均为空）→ 跟随角色卡自己的模型绑定
 *  - 已配置成员模型 → 用这一份独立配置覆盖，效果等同于 Operit 单模型配置
 *
 * 这样普通群组保持原版行为，而需要「每个成员一个模型」的群组可以逐个填。
 */
data class GroupMemberConfig(
    val characterCardId: String,
    val orderIndex: Int = 0,
    /**
     * 管理员成员。群聊的发言调度默认由 ROLE_RESPONSE_PLANNER 模型决定，
     * 标记为管理员后改用这个成员自己的模型来规划谁发言。
     *
     * 一个群最多一个管理员；[CharacterGroupCard] 的规范化逻辑会保证这一点。
     * Gson 反序列化时旧数据没有这个字段，默认 false，所以升级不会破坏已有群组。
     */
    val isAdmin: Boolean = false,

    // ---- 成员独立模型配置（留空则跟随角色卡）----
    /** 接口地址，如 https://api.deepseek.com */
    val apiEndpoint: String = "",
    /** API 密钥 */
    val apiKey: String = "",
    /** 模型名，如 deepseek-chat */
    val modelName: String = "",
    /** 供应商类型，存 [ApiProviderType] 的名字 */
    val apiProviderTypeId: String = ApiProviderType.OPENAI_GENERIC.name,
    val temperature: Float = 1.0f,
    val maxTokens: Int = 4096,
) {
    /** 是否配置了独立模型 */
    val hasOwnModel: Boolean
        get() = apiEndpoint.isNotBlank() && modelName.isNotBlank()

    /**
     * 该成员专属模型配置在 ModelConfigManager 里的 id。
     * 用固定前缀避免与用户手建的配置冲突，也保证同一成员每次拿到同一个 id。
     */
    val derivedConfigId: String
        get() = "group_member_$characterCardId"

    /** 群里显示的名字（跟随角色卡，角色卡缺失时用 id 兜底） */
    fun displayName(card: CharacterCard?): String =
        card?.name?.trim()?.takeIf { it.isNotBlank() } ?: characterCardId
}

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
) {
    val adminMember: GroupMemberConfig?
        get() = members.firstOrNull { it.isAdmin }
}