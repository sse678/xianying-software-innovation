package com.xianying.beta.domain.intent

import com.xianying.beta.domain.model.IntentTheme

object ConceptDictionary {
    private val aliases = mapOf(
        IntentTheme.FIRST_EXPERIENCE to listOf("第一次", "首次", "初次"),
        IntentTheme.INTEREST_CHANGE to listOf("兴趣变化", "兴趣", "爱好"),
        IntentTheme.TRAVEL to listOf("旅行", "旅游", "出游", "旅途", "出行"),
        IntentTheme.FRIENDSHIP to listOf("友情", "朋友", "闺蜜", "兄弟", "好友", "友谊"),
        IntentTheme.GRADUATION to listOf("毕业季", "毕业", "学位服"),
        IntentTheme.CAMPUS_LIFE to listOf("校园", "学校", "大学", "开学", "军训", "宿舍", "课堂"),
    )

    private val prompts = mapOf(
        IntentTheme.FIRST_EXPERIENCE to listOf(
            "a photo of a first experience milestone",
            "trying something new for the first time",
        ),
        IntentTheme.INTEREST_CHANGE to listOf(
            "a photo of a hobby practice",
            "personal interest and growth over time",
        ),
        IntentTheme.TRAVEL to listOf(
            "a travel photo of scenery and journeys",
            "a trip landscape with friends",
        ),
        IntentTheme.FRIENDSHIP to listOf(
            "a photo of friends spending time together",
            "friendship moments with people smiling",
        ),
        IntentTheme.GRADUATION to listOf(
            "a graduation ceremony photo with gown",
            "graduation celebration on campus",
        ),
        IntentTheme.CAMPUS_LIFE to listOf(
            "campus life photo of students",
            "university daily life scene",
        ),
    )

    private val objects = linkedMapOf(
        "海边" to "beach and sea",
        "日落" to "sunset",
        "日出" to "sunrise",
        "猫" to "cat",
        "狗" to "dog",
        "美食" to "food",
        "山" to "mountain",
        "夜景" to "night city view",
        "花" to "flowers",
        "雪" to "snow",
        "球赛" to "sports match",
        "演出" to "stage performance",
        "城市" to "city",
        "天空" to "sky",
        "湖" to "lake",
    )

    fun themeAliases(theme: IntentTheme): List<String> = aliases.getValue(theme)

    fun themePrompts(theme: IntentTheme): List<String> = prompts.getValue(theme)

    fun objectConcepts(): Map<String, String> = objects
}
