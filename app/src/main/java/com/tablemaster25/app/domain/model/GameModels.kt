package com.tablemaster25.app.domain.model

enum class GameModeId(
    val title: String,
    val subtitle: String,
    val badge: String
) {
    BALLOON_POP("Balloon Pop", "Pop floating answer balloons before they drift away!", "COMBO"),
    TREASURE_HUNT("Treasure Hunt", "Unlock chests across secret math maps!", "ADVENTURE"),
    MATH_RACING("Math Racing", "Turbo-charge your racer against AI or friends!", "SPEED"),
    MONSTER_BOSS("Monster Boss Battle", "Defeat math bosses across 5 elemental worlds!", "BOSS"),
    SPEAK_AND_SOLVE("Speak & Solve", "Answer questions using your voice or keypad!", "VOICE"),
    MEMORY_MATCH("Memory Match", "Match multiplication pairs with products!", "BRAIN"),
    SPEED_CHALLENGE("Speed Challenge", "Beat the 5-second clock for huge multipliers!", "5s BLITZ"),
    SURVIVAL_MODE("Survival Mode", "3 hearts, endless escalating tables!", "ENDLESS"),
    REVERSE_CHALLENGE("Reverse Challenge", "Find the missing factors (144 = ? × ?)", "REVERSE")
}

data class MonsterBoss(
    val id: String,
    val name: String,
    val worldName: String,
    val maxHp: Int,
    val tableRange: IntRange,
    val specialAbility: String,
    val rewardCoins: Int,
    val rewardDiamonds: Int,
    val accentColorHex: Long
)

object GameCatalog {
    val bosses = listOf(
        MonsterBoss("boss_1", "Slime Digit", "Emerald Meadow (Tables 1–5)", 100, 1..5, "Bouncy Distractors", 80, 2, 0xFF06D6A0),
        MonsterBoss("boss_2", "Frost Golem", "Glacier Peaks (Tables 6–10)", 140, 6..10, "Time Freeze Chill", 130, 3, 0xFF4CC9F0),
        MonsterBoss("boss_3", "Volt Viper", "Neon Canyon (Tables 11–15)", 180, 11..15, "Lightning Shuffle", 180, 5, 0xFFFFD166),
        MonsterBoss("boss_4", "Magma Titan", "Obsidian Core (Tables 16–20)", 220, 16..20, "Armor Shield (2x Hit)", 250, 7, 0xFFF77F00),
        MonsterBoss("boss_5", "Chrono Dragon", "Astral Citadel (Tables 21–25)", 280, 21..25, "Grandmaster Fury", 400, 12, 0xFFE63946)
    )

    val racingTracks = listOf(
        "Neon Speedway" to (1..10),
        "Desert Mirage" to (6..15),
        "Arctic Drift" to (11..20),
        "Cosmic Orbit" to (16..25)
    )

    val treasureMaps = listOf(
        "Pirate Cove" to (1..8),
        "Jungle Temple" to (6..15),
        "Crystal Cavern" to (11..20),
        "Sky Fortress" to (16..25)
    )

    data class ShopItem(
        val id: String,
        val category: String, // "AVATAR", "ROBOT", "CAR", "THEME"
        val name: String,
        val description: String,
        val priceCoins: Int,
        val priceDiamonds: Int,
        val previewHex: Long
    )

    val shopItems = listOf(
        ShopItem("avatar_astronaut", "AVATAR", "Star Explorer", "Cosmic helmet badge", 0, 0, 0xFF4CC9F0),
        ShopItem("avatar_ninja", "AVATAR", "Number Ninja", "Stealth math master", 150, 0, 0xFF7209B7),
        ShopItem("avatar_wizard", "AVATAR", "Arcane Wizard", "Spellbook of 25 tables", 300, 2, 0xFFFFD166),
        ShopItem("avatar_crown", "AVATAR", "Golden Monarch", "Royal Grandmaster crest", 0, 15, 0xFFF77F00),

        ShopItem("robot_classic", "ROBOT", "Classic MATHY", "Friendly cyan-blue bot", 0, 0, 0xFF4CC9F0),
        ShopItem("robot_gold", "ROBOT", "Cyber Gold MATHY", "Gleaming championship chassis", 250, 0, 0xFFFFD166),
        ShopItem("robot_emerald", "ROBOT", "Bio-Bot MATHY", "Emerald glow circuits", 200, 1, 0xFF06D6A0),
        ShopItem("robot_cosmic", "ROBOT", "Nebula MATHY", "Starlight visor & purple core", 0, 10, 0xFF9D4EDD),

        ShopItem("car_bolt", "CAR", "Cyan Bolt", "Starter turbo racer", 0, 0, 0xFF4CC9F0),
        ShopItem("car_flame", "CAR", "Blaze GT", "Fiery orange nitro machine", 180, 0, 0xFFF77F00),
        ShopItem("car_phantom", "CAR", "Phantom X", "Sleek violet hypercar", 350, 3, 0xFF7209B7),
        ShopItem("car_nova", "CAR", "Hyper Nova", "Diamond-tier apex car", 0, 12, 0xFFE63946),

        ShopItem("theme_arcade", "THEME", "Neon Arcade", "Deep space indigo & cyan", 0, 0, 0xFF0D132B),
        ShopItem("theme_emerald", "THEME", "Emerald Forest", "Fresh teal & mint energy", 200, 0, 0xFF0B3B2E),
        ShopItem("theme_sunset", "THEME", "Solar Sunset", "Warm amber & crimson glow", 250, 2, 0xFF3A1C3E),
        ShopItem("theme_royal", "THEME", "Royal Obsidian", "Luxury gold & obsidian", 0, 8, 0xFF1A1625)
    )
}
