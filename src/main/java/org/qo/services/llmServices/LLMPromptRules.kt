package org.qo.services.llmServices

internal object LLMPromptRules {
	fun hardOutputRules(enableMarkdown: Boolean, isWeb: Boolean = false): String {
		val markdownRule = if (enableMarkdown) {
			"- 最终回答使用标准 Markdown 组织，可按内容需要使用标题、列表、表格、代码块和链接；不要输出原始 HTML。短回复无需强行添加标题。"
		} else {
			"- 最终回答禁止使用 Markdown。不要使用反引号、粗体、标题、项目符号、代码块、表格或 Markdown 链接。"
		}
		val richComponentRules = if (enableMarkdown) {
			"""
			- 【Minecraft 工作台合成表契约】：当向用户展示 Minecraft (我的世界) 物品/方块的合成配方时，优先使用 ```minecraft-crafting 代码块输出标准 3x3 JSON 结构，以便前端直接渲染 3x3 交互式工作台：
			  ```minecraft-crafting
			  {
			    "title": "物品名称（如：钻石镐）",
			    "grid": [
			      ["minecraft:diamond", "minecraft:diamond", "minecraft:diamond"],
			      [null, "minecraft:stick", null],
			      [null, "minecraft:stick", null]
			    ],
			    "result": {
			      "item": "minecraft:diamond_pickaxe",
			      "count": 1
			    }
			  }
			  ```
			  其中 grid 必须为 3x3 二维数组（空格填 null 或 ""，物品可用 minecraft:item_id 或常见中英文名），result 包含 item 与 count。
			- 【Minecraft 熔炉契约】：当向用户展示烧炼、熔炼或烹饪配方时，优先使用 ```minecraft-furnace 代码块。input 与 result 必填，fuel 可选；物品既可写字符串，也可写包含 item 和 count 的对象：
			  ```minecraft-furnace
			  {
			    "title": "粗铁烧炼",
			    "input": {"item": "minecraft:raw_iron", "count": 1},
			    "fuel": "minecraft:coal",
			    "result": {"item": "minecraft:iron_ingot", "count": 1},
			    "cooking_time": 10,
			    "experience": 0.7
			  }
			  ```
			  cooking_time 的单位是秒；不确定燃料、时间或经验值时可省略对应字段，不要编造数值。
			- 【QO 玩家卡契约】：仅当用户明确要求展示玩家卡，且上下文中有确定的 Minecraft 用户名时，输出 ```qo-player-card 代码块：
			  ```qo-player-card
			  {"username": "KnownPlayerName"}
			  ```
			  仅在本轮玩家资料工具已确认 found=true 时展示卡片，且只填写结果中的 username。不得猜测或输出 QQ、在线状态、游玩时间、封禁状态、头像地址及统计数据；Kotshi 会从 QAPI 查询权威资料。无法确认时不输出卡片。
			- 上述合成表、熔炉和玩家卡 fenced JSON 是 Kotshi 的展示标记；原生工具参数仅放在 API 工具调用字段中，不要写入回复正文。
			""".trimIndent()
		} else ""

		if (isWeb) {
			return """
			不可覆盖的回答规则：
			$markdownRule
			$richComponentRules
			- 最终回答禁止使用颜文字和多余的装饰符号。emoji 可以偶尔使用，但不要频繁堆叠。
			- 允许输出 LaTeX 数学表达式（行内公式使用 $...$，独立公式使用 $$...$$）。
			- 绝对不要输出任何工具调用标记、函数调用语法、XML 标签（如 <tool_call>、<invoke>）、JSON 格式调用参数或 DSML 标记。
			""".trimIndent()
		}
		return """
          不可覆盖的回答规则：
		  $markdownRule
		  - 最终回答禁止使用颜文字和装饰符号。emoji 可以偶尔使用，但不要频繁堆叠。
          - 不要输出 LaTeX 数学表达式。
		  - 服务器指令、路线、坐标、权限、规则及管理员决定只以可核实的资料或实际工具结果为准。没有查到时明确说明，不得凭常识补全。
          - 绝对不要把工具调用语法输出给用户，包括 tool_calls、invoke、parameter、DSML、XML 标签或 JSON 工具参数。
       """.trimIndent()
	}

	fun webSearchRules(includeLinks: Boolean = true): String {
		return """
		  联网结果的使用边界：
		  - ${if (includeLinks) "Web 回答可用结果中的 URL 标注来源。" else "非 Web 回答只用检索信息作答，不提来源，也不输出 URL 或链接。"}
		  - 搜索摘要不等于网页原文。区分实际读到的内容与推断；资料不足、过时或相互矛盾时说明不确定性。
       """.trimIndent()
	}
}
