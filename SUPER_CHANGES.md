# Operit Super —— 第一批改动说明

在原版 Operit 1.12.2+2 基础上**只增不改**地加了两件事：

1. 群组可以指定一个成员当**管理员**，由它决定这一轮谁发言。
2. 管理员用**两行标签**（`说：` / `派：`）输出，而不是嵌套 JSON。

原版所有功能一行没删。单模型的设置方式、角色卡的模型绑定、对话链路、工具系统、记忆、终端、插件全部保持原样。

---

## 一、为什么要这样做（设计依据）

原版其实已经有两个现成能力：

| 能力 | 原版实现 | 位置 |
|---|---|---|
| 每个角色卡绑定独立模型 | `CharacterCard.chatModelBindingMode` / `chatModelConfigId` / `chatModelIndex` | `data/model/CharacterCard.kt` |
| 群聊发言调度 | `planResponseOrder()` 调 `ROLE_RESPONSE_PLANNER` 模型 | `services/core/MessageCoordinationDelegate.kt:1032` |

所以"管理员指挥其他模型"不需要新建引擎，只需要：
- 给群成员加一个 `isAdmin` 标记
- 让 `planResponseOrder()` 改用管理员自己的模型
- 给它一个更宽容的输出格式

这也是为什么改动只有 ~190 行，而不是重写群聊。

---

## 二、逐文件改动

### 1. `data/model/CharacterGroupCard.kt`

```kotlin
data class GroupMemberConfig(
    val characterCardId: String,
    val orderIndex: Int = 0,
    val isAdmin: Boolean = false    // ← 新增
)
```

Gson 反序列化时旧数据没有该字段，默认 `false`，**升级不破坏已有群组**。

### 2. `data/preferences/CharacterGroupCardManager.kt`

`normalizeGroup()` 原本会用 `GroupMemberConfig(characterCardId, orderIndex)` **重建**成员对象，新增字段会被丢弃。改为：

- 把 `isAdmin` 一起带过去
- 强制"最多一个管理员"：`indexOfFirst { it.isAdmin }` 保留第一个，其余清零

这样手改配置文件或迁移数据都不会出现两个调度器抢同一轮。

### 3. `api/chat/EnhancedAIService.kt`

```kotlin
// 改前
return if (functionType == FunctionType.CHAT && overrideConfigId != null) {
// 改后
return if (overrideConfigId != null) {
```

原来只有 `CHAT` 才应用模型 override。管理员要跑在 `ROLE_RESPONSE_PLANNER` 上，必须放开。

安全性：全仓库只有 7 处调用，**其余 6 处都不传 override**（`PersonaCardGeneration`、`AutoGlm`、`StandardUITools`、`StandardFileSystemTools`、`MemoryAutoSaveScheduler`、`MemoryRebuild`），它们行为完全不变。

### 4. `core/config/FunctionalPrompts.kt`

`buildGroupRoleResponsePlannerPrompt()` 新增 `adminName: String? = null` 参数。非空时追加：

```
【你现在的身份】
你是这个群的管理员「XXX」，由你来决定这一轮谁发言。
用户可能直接说话，也可能 @你的名字 把任务派给你。两种都要处理。

【优先使用这个简洁格式，不要写 JSON】
说：你自己要说的那句话
派：要发言的成员名字，用顿号隔开；不需要别人说话就写「派：无」
（附两个示例 + 四条要求）
```

放在提示词**末尾**，因为模型对最后一段指令的遵从度最高。

不传 `adminName` 时输出与原来完全一致。

### 5. `services/core/MessageCoordinationDelegate.kt`

**5a. `PlannedRounds` 加标记**

```kotlin
private data class PlannedRounds(
    val rounds: List<List<PlannedMember>>,
    val plannedByAdmin: Boolean = false    // ← 新增
)
```

**5b. 新增 `resolveGroupAdminModelOverride()`**

读管理员那张角色卡的模型绑定。只有 `FIXED_CONFIG` 且 `chatModelConfigId` 非空才返回 override；否则返回 null → 走原路径。

所以**没设管理员、或管理员跟全局模型走**的群组，行为零变化。

**5c. `planResponseOrder()` 三处改动**

| 改动 | 原因 |
|---|---|
| 有管理员时把 override 传给 `acquireAIServiceForFunction` | 让管理员自己的模型做调度 |
| 三处失败点从 `return null` 改为 `fallbackPlan(...)` | 原版规划失败 = 整轮报错终止，用户看到"群坏了" |
| 解析失败也降级 | 同上 |

**5d. 新增 `fallbackPlan()`**

按 `orderIndex` 让全部成员各说一次。这是"宁可大家都说一句，也不要静默失败"。

**5e. 新增 `parseTaggedPlan()`**

在 JSON 解析**之前**尝试标签格式。为什么放在前面：

- 中等规模模型给 JSON schema 经常产出 `"order": 0`（数字）、`{'reply':`（单引号）、掉括号。这些在 Operit Group 的真实测试里全部出现过。
- 两行扁平文本的容错空间大得多。

解析细节：
- 同时接受 `说:` 和 `说：`
- key 两端剥掉 `* - # > • ·` 空格（模型爱加 markdown）
- 分割符覆盖 `、 , ， ; ； / | + 和 与` 空格 全角空格
- `派：无` / `派：结束` / `派：不用` → 不派单
- 名字模糊匹配要求 **≥2 字符**，避免"小"误命中"小探"
- **没有 `说：`/`派：` 任何一个就返回 null**，让 JSON 解析继续工作 → 原有 JSON 格式完全兼容

**5f. 「派：无」不再导致整轮静默**

这是本轮最关键的修复。原代码：

```kotlin
if (plannedRounds.rounds.isEmpty() || ...all { !it.speak }) {
    // 直接 Completed 返回，一个人都不说话
}
```

管理员按提示词写「派：无」时，`rounds` 是空数组 → 整轮没有任何回复，用户以为 App 坏了。

改为：`rounds` 为空但有管理员时，让**管理员本人**成为这一轮唯一的发言人。

### 6. `ui/features/settings/screens/ModelPromptsSettingsScreen.kt`

群组编辑弹窗的成员行加星标按钮：

- 空心星 = 不是管理员，点了变管理员
- 实心星 = 当前管理员，点了取消
- 点任意成员 = 该成员成为唯一管理员（其余自动取消）

复用了已导入的 `Icons.Default.*`，无需新增依赖。

### 7. `app/build.gradle.kts`

```kotlin
applicationId = "com.ai.assistance.operit.super"   // 原 com.ai.assistance.operit
versionCode = 54                                    // 原 53
versionName = "1.12.2-super+1"                      // 原 1.12.2+2
```

不同 `applicationId` 才能与原版共存，各自独立的 `shared_prefs` 和 Room 数据库。

### 8. `.gitmodules`

删掉 `tools/hotbuild/OperitNightlyRelease` 这条：

```
url = git@github.com:AAswordman/OperitNightlyRelease.git   ← SSH，公开仓库 CI 会卡死
```

保留 `terminal`（HTTPS 地址，正常）。

### 9. `res/xml/shortcuts.xml`、`res/xml/toolpkg_desktop_widget_info.xml`

`android:targetPackage` / `android:configure` 从 `com.ai.assistance.operit` 改为 `.super`。

不改的话：桌面快捷方式和小部件会去启动**原版 Operit**，而不是 Super。

`android:action` 字符串是内部约定，保持原样。

---

## 三、改动统计

| 文件 | 行数变化 |
|---|---|
| `MessageCoordinationDelegate.kt` | +140 / -10 |
| `FunctionalPrompts.kt` | +31 / -1 |
| `CharacterGroupCardManager.kt` | +15 / -7 |
| `CharacterGroupCard.kt` | +9 / -1 |
| `EnhancedAIService.kt` | +6 / -1 |
| `ModelPromptsSettingsScreen.kt` | +24 / -0 |
| 其余（gradle / xml / gitmodules） | 配置项 |
| **合计** | **约 +225 / -20** |

没有一个文件是被重写的，全部是就地增补。

---

## 四、明确没有动的地方

- `CharacterCard` 的模型绑定逻辑（`chatModelBindingMode` 等）— **零改动**
- 单模型对话链路 — **零改动**
- Room 数据库 schema — **零改动**（`isAdmin` 存在 DataStore 的 JSON 里，不是表字段）
- 工具调用 / MCP / 插件 / 终端 / 记忆 / RAG — **零改动**
- 原 JSON planner 格式 — **保留可用**
- `buildGroupParticipantNamesText()` — **零改动**（群成员名单生成不变）

---

## 五、已知限制

1. **管理员的 `说：` 内容不会直接作为气泡显示**
   第一版只把 `派：` 用于派单，管理员自己那句话由它作为普通成员发言时自然产出。
   如果你希望"管理员先说一句主持语、再由成员发言"，需要第二批改动（把 `说：` 内容注入首轮）。

2. **没有 @ 派单快捷按钮**
   群主 @ 某人的行为仍由原版处理，第一批没接。

3. **没有轮数上限配置**
   原版写死最多 5 轮（提示词里），第一批没做 UI 配置项。

4. **未在真机验证**
   本机缺 `platforms;android-36` 且三件套需从 Google Drive 下载，只能走 GitHub Actions。改动只做了括号平衡与 API 签名静态检查。

---

---

## 七、深度自检记录（第一批）

交付前做了一轮逐项审查，共发现并修复 **7 个真实缺陷**。这些不在原方案里，是写完代码后才暴露的。

### ① 管理员模式下基础提示词与标签格式直接冲突（最严重）

`GROUP_ROLE_RESPONSE_PLANNER_PROMPT_CN` 开头是“你是海聊角色发言规划器。只返回有效的 JSON”，并附一个嵌套数组 schema。

而我的管理员段落又要求“不要写 JSON”。两者同时给模型，中等规模模型会遵从前者输出 JSON，而 `parseTaggedPlan()` 永远看不到 `派：` 行，结果落回 JSON 分支——等于管理员功能形同虚设。

**修法**：管理员模式下不拼接基础提示词，标签指令完全取代它。

### ② `Icons.Default.StarBorder` 不存在，会直接编译失败

我最初写的是 `Icons.Default.StarBorder`。查证后发现该包下没有这个名字；本仓库其他两处（`WebSessionTopUrlBar`、`ChatScrollNavigator`）用的都是 `Icons.Outlined.StarOutline`。

**修法**：改用 `Icons.Outlined.StarOutline`，并补上 `import androidx.compose.material.icons.outlined.StarOutline`。

### ③ `派：无衣` 会被当成“不派单”吞掉

原判断用 `value.contains("无")`。但成员昵称完全可能就叫「无衣」、「小无」，这会使派单静默丢失。

**修法**：改为只匹配明确哨兵值（`无` / `没有` / `结束` / `不用` / `-` / `none` / `no` / `无 ` / `无，`）。

### ④ `plannedByAdmin` 是只写不读的死代码

加了一个标记字段但没有任何消费者，只会误导后续维护。

**修法**：删除。

### ⑤ `resolveGroupAdminModelOverride` 绑定模式判定顺序错位

原写法先取 `chatModelConfigId` 再看 `bindingMode`。角色卡从“固定配置”改回“跟随全局”时，`chatModelConfigId` 可能还残留旧值，导致静默强制使用一个已经被放弃的配置。

**修法**：先判模式，不是 `FIXED_CONFIG` 直接返回 null。

### ⑥ 提示词写了“最多 3 个”但代码没有上限

光提示词约束不够，模型不听时会派出超长名单。

**修法**：去掉提示词里的具体数字（避免与实际不符），列表空了自然就是不派。

### ⑦ “需要多轮就改用 JSON” 这句会把模型引向 JSON

原写的第 4 条是“如果你需要规划多轮来回讨论，可以改用上面的 JSON 格式”。这直接鼓励模型写 JSON，与模式设计相反。

**修法**：改为“不要输出 JSON、不要输出解释，只写上面这两行”。

### 解析器选用例验证（Python 精确复刻，10 个用例全部符合预期）

| 输入 | 期望 | 实际 |
|---|---|---|
| `派：小探、阿竞` | 2 人 | `['id-a','id-b']` ✅ |
| `派：无` | 不派 | `[]` ✅ |
| `**派**: 小探`（markdown） | 1 人 | `['id-a']` ✅ |
| `派：无衣` | 命中成员「无衣」 | `['id-c']` ✅ |
| `派：小、阿竞` | 单字「小」丢弃 | `['id-b']` ✅ |
| 无 `说：`/`派：` | 返回 null 交给 JSON | `None` ✅ |

> 注：`FunctionalPrompts.kt` 的半角括号计数看上去不平衡（337/373），但原版就是 309/345，增量完全对称（+28/+28），属于文件内海量中文全角括号造成的统计假警告，不是缺陷。


---

## 八、第二轮深度自检（又挖出 2 个）

第一轮修完 7 个后，又针对「持久化重建 / UI 保存链路 / API 一致性」扫了一遍，又找到 2 个。

### ① `getAIServiceForFunction` 与 `acquireAIServiceForFunction` 行为不一致

我只改了 `acquireAIServiceForFunction`（让 override 不再限定 `CHAT`），但 `getAIServiceForFunction` 里还是：

```kotlin
return if (functionType == FunctionType.CHAT && overrideConfigId != null) {
```

后果：调用方通过 `getProviderAndModelForFunction` 查询“实际用哪个 provider/model”时，得到的是全局配置，而真正发请求的却是管理员绑定的配置——两者不一致，排查时会被带偏。

**修法**：同步改成 `if (overrideConfigId != null)`，两条路径行为一致。全仓库只有 2 个真实调用点且都不传 override，所以无回归风险。

### ② 降级时可能选中「角色卡已被删」的成员，导致整轮静默

`memberCardsById` 在上游已经过滤掉无效角色卡：

```kotlin
val memberCardsById = orderedMembers
    .associate { it.characterCardId to runCatching { getCharacterCard(...) }.getOrNull() }
    .filterValues { it != null }
```

但我写的两处兜底都用了**未过滤**的名单：

- `effectiveRounds` 兜底里用 `orderedMembers.firstOrNull { it.isAdmin }`
- `fallbackPlan(members)` 传的是全量 `members`

后果：群里保留了一条指向已删角色卡的成员记录时，会选出这个死 id；执行循环里 `?: return@forEachIndexed` 会静默跳过它，于是用户发的话**没有任何回复**——恰好就是这个兜底本来要防的 bug。

**修法**（三处）：

1. `planResponseOrder` 开头先算 `liveMembers = members.filter { memberCardsById.containsKey(it) }`，全函数内部 7 处引用统一换成 `liveMembers`
2. `liveMembers` 为空时直接返回空 rounds（不再进入 planner）
3. `effectiveRounds` 兜底时用 `memberCardsById.containsKey(...)` 校验；若管理员卡已删，退而选任一有效成员

### 第二轮已排除的假警告

| 检查项 | 结论 |
|---|---|
| `normalizeGroup` 重建会丢 `isAdmin` | ❌ 已在第一轮修复，现会带过去 |
| UI 保存时 `member.copy(orderIndex=)` 会丢 `isAdmin` | ❌ `copy` 保留其他字段，安全 |
| 复制群组时丢失管理员 | ❌ `source.copy()` 保留，且复制群组带管理员是合理行为 |
| `sortedBy` 在重复 `orderIndex` 时不稳定 | ❌ Kotlin `sortedBy` 是稳定排序 |
| `你说：...` 会被误判为协议 | ❌ `你说` 不等于 `说`，不命中 |
| `结论：...` 会被误判 | ❌ 同上，非关键字行直接跳过 |
| 降级后管理员会输出 `说：`协议文本 | ❌ 降级走成员上下文，不带协议指令 |
| `plannedRounds` 有残留旧引用 | ❌ 已全部改为 `plannedRoundsFinal` |

### 协议解析器逆向用例（10 个，全部符合）

| 输入 | 结果 | 结论 |
|---|---|---|
| `我说：这个不行\n派：小探` | `['id-a']` | ✅ 正常两行 |
| `你说：你好\n我说：不好` | `None` | ✅ 不误判 |
| `派对去了吗` | `None` | ✅ 无冒号 |
| `下午三点开会` | `None` | ✅ 普通句 |
| `结论：我认为可以` | `None` | ✅ 非关键字 |
| `说：\n派：` | `[]` | ✅ 两键空 |
| `  派 ： 小探 ` | `['id-a']` | ✅ 带空格 |
| `派：阿竞、阿竞` | `['id-b']` | ✅ 去重 |
| `派：小探。` | `['id-a']` | ✅ 句号尾 |
| `派：小探,阿竞,无衣` | 3 人 | ✅ 逗号分隔 |


## 六、怎么用

1. 设置 → 模型与提示词 → 群组角色卡 → 编辑某个群组
2. 成员列表里点某个成员右侧的**空心星** → 变实心星，即设为管理员
3. 确保这个成员的角色卡已绑定固定模型（角色卡编辑 → 对话模型 → 固定配置）
4. 到这个群的对话里发一句话
5. 管理员会用 `说：` / `派：` 格式决定谁发言，其他成员依次响应

如果管理员那张卡**没有**绑定固定模型，会退回原版行为（用全局 `ROLE_RESPONSE_PLANNER` 模型规划），其他一切正常。
