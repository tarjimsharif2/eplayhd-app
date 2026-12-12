package net.eplayhd.app

import java.text.Normalizer

/**
 * Football pitch lineup — faithful port of pitch_parse_position(),
 * pitch_detect_formation() and pitch_build_rows() from
 * ~/workspace/eplayhd-php/index.php (themselves a port of the
 * original FootballPitchLineup component). Do not approximate:
 * a drift here puts a player in the wrong row of the pitch.
 *
 * Pure Kotlin (stdlib only, no Android calls) so the row logic can
 * be reasoned about without a device. The Activity renders the
 * returned rows: Team B on top, Team A rows reversed at the bottom,
 * exactly as pitch_render() does.
 */

/** One player placed in a pitch row, with the row's side position. */
data class PitchCell(val player: PlayingXiPlayer, val side: Int)

/** Rows of cells plus the formation label to show ("" = none). */
data class PitchRows(val rows: List<List<PitchCell>>, val formationLabel: String)

object PitchLineup {

    /** Team A jersey colours from pitch_render(): navy / white. */
    val COLORS_A: Pair<String, String> = "#1e3a8a" to "#ffffff"

    /** Team B jersey colours from pitch_render(): dark red / pale yellow. */
    val COLORS_B: Pair<String, String> = "#991b1b" to "#fde68a"

    /** True when the pitch view can render: any starter carries a
     * formation string or a usable role (render_playing_xi rule). */
    fun isPitchUsable(starters: List<PlayingXiPlayer>): Boolean =
        starters.any { it.formation.isNotBlank() || it.role.isNotBlank() }

    /** Starters only (bench excluded), in feed order. */
    fun starters(players: List<PlayingXiPlayer>): List<PlayingXiPlayer> =
        players.filter { !it.isBench }

    /** Bench only, in feed order. */
    fun bench(players: List<PlayingXiPlayer>): List<PlayingXiPlayer> =
        players.filter { it.isBench }

    fun buildRows(starters: List<PlayingXiPlayer>): PitchRows {
        val formation = detectFormation(starters)
        val (rows, label) = buildRowsWithFormation(starters, formation)
        return PitchRows(rows, label)
    }

    /**
     * Mirror of pitch_detect_formation(): the first formation string
     * matching ^\d+(-\d+)+$, else null.
     */
    fun detectFormation(starters: List<PlayingXiPlayer>): String? {
        val pattern = Regex("^\\d+(-\\d+)+$")
        for (p in starters) {
            val f = p.formation.trim()
            if (f.isNotEmpty() && pattern.matches(f)) return f
        }
        return null
    }

    private data class Parsed(
        val player: PlayingXiPlayer,
        val row: Int,
        val side: Int,
        val place: Int
    )

    private fun buildRowsWithFormation(
        starters: List<PlayingXiPlayer>,
        formation: String?
    ): Pair<List<List<PitchCell>>, String> {
        val parsed = starters.map { p ->
            val (row, side) = parsePosition(p.role)
            Parsed(p, row, side, p.formationPlace ?: 999)
        }
        val sizes: List<Int>? = formation?.let {
            val list = it.trim().split("-").mapNotNull { s -> s.toIntOrNull() }.filter { n -> n > 0 }
            if (list.isEmpty()) null else list
        }
        // Goalkeepers: row 0 OR formation place 1, sorted by place.
        val gk = parsed.filter { it.row == 0 || it.place == 1 }.sortedBy { it.place }
        val out = parsed.filter { it.row != 0 && it.place != 1 }
            .sortedWith(compareBy({ it.row }, { it.side }, { it.place }))
        if (sizes != null && gk.size >= 1 && sizes.sum() == out.size) {
            val rows = ArrayList<List<PitchCell>>()
            rows.add(listOf(PitchCell(gk[0].player, 50)))
            var cursor = 0
            for (size in sizes) {
                val slice = out.subList(cursor, cursor + size)
                rows.add(slice.map { PitchCell(it.player, it.side) })
                cursor += size
            }
            return rows to (formation ?: "")
        }
        // Fallback: group by parsed position row.
        val gkList = ArrayList<PlayingXiPlayer>()
        val outfield = ArrayList<PlayingXiPlayer>()
        for (p in starters) {
            val (row) = parsePosition(p.role)
            if (row == 0) gkList.add(p) else outfield.add(p)
        }
        val sorted = outfield.map { p ->
            val (row, side) = parsePosition(p.role)
            Parsed(p, row, side, p.formationPlace ?: 999)
        }.sortedWith(compareBy({ it.row }, { it.side }))
        val rows = ArrayList<List<PitchCell>>()
        if (gkList.isNotEmpty()) {
            rows.add(gkList.map { PitchCell(it, 50) })
        }
        val useSizes =
            if (sizes != null && sizes.sum() == sorted.size) sizes else null
        if (useSizes != null) {
            var cursor = 0
            for (size in useSizes) {
                val slice = sorted.subList(cursor, cursor + size)
                    .sortedBy { it.side }
                val built = slice.mapIndexed { i, x ->
                    val side = if (size == 1) 50 else Math.round(10 + 80.0 * i / (size - 1)).toInt()
                    PitchCell(x.player, side)
                }
                rows.add(built)
                cursor += size
            }
        } else {
            val grouped = LinkedHashMap<Int, MutableList<Parsed>>()
            for (x in sorted) grouped.getOrPut(x.row) { ArrayList() }.add(x)
            for (r in 1..5) {
                val g = grouped[r] ?: continue
                val ordered = g.sortedBy { it.side }
                rows.add(ordered.map { PitchCell(it.player, it.side) })
            }
        }
        val startIdx = if (gkList.isNotEmpty()) 1 else 0
        val outSizes = ArrayList<Int>()
        for (i in startIdx until rows.size) {
            if (rows[i].isNotEmpty()) outSizes.add(rows[i].size)
        }
        return rows to outSizes.joinToString("-")
    }

    /**
     * Mirror of pitch_parse_position(): role -> (row, side).
     * Rows: 0 goalkeeper, 1 defence, 2 defensive midfield,
     * 3 midfield, 4 attacking midfield/wing, 5 forward.
     * Side: 5 far left .. 95 far right, 50 centre.
     */
    fun parsePosition(role: String?): Pair<Int, Int> {
        val raw = role?.trim().orEmpty()
        if (raw.isEmpty()) return 3 to 50
        val clean = raw.replace(Regex("[-./\\\\]+"), " ").trim().uppercase()
        val parts = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val p0 = parts.getOrNull(0).orEmpty()
        val p1 = parts.getOrNull(1).orEmpty()
        fun side(token: String, def: Int = 50): Int {
            return when (token.uppercase()) {
                "L", "LEFT" -> 15
                "R", "RIGHT" -> 85
                "C", "CENTRE", "CENTER", "CENTRAL" -> 50
                else -> def
            }
        }
        when (p0) {
            "G", "GK", "POR", "GL", "PT", "TW",
            "GOALKEEPER", "PORTERO", "GOLEIRO", "GARDIEN",
            "TORWART", "PORTIERE", "KEEPER" -> return 0 to 50
            "LB", "LWB" -> return 1 to 5
            "RB", "RWB" -> return 1 to 95
            "CB", "CD", "DC", "BK", "SW", "LIB",
            "LIBERO", "STOPPER", "CENTREBACK", "CENTERBACK",
            "D", "DF", "DEF", "DEFENDER" -> return 1 to side(p1, 50)
            "WB" -> return 1 to side(p1, 50)
            "DM", "CDM", "DMF", "MDC", "VOL",
            "ANCHOR", "PIVOT", "HOLDING", "DESTROYER",
            "REGISTA", "SEGUNDO" -> return 2 to side(p1, 50)
            "CM", "CMF", "MC", "MF", "MED",
            "MEZZALA", "MEZZ", "BOX", "BTB",
            "M", "MID", "MIDFIELD", "MIDFIELDER" -> return 3 to side(p1, 50)
            "LM", "ML" -> return 3 to 10
            "RM", "MR" -> return 3 to 90
            "AM", "CAM", "AMF", "MAC", "OMA",
            "TQ", "TREQUARTISTA", "ENGANCHE", "MEDIAPUNTA",
            "FANTASISTA", "PLAYMAKER" -> return 4 to side(p1, 50)
            "LW", "OL", "WL", "AML", "LA" -> return 4 to 5
            "RW", "OR", "WR", "AMR", "RA" -> return 4 to 95
            "IL", "IF" -> return 4 to side(p1, 15)
            "IR" -> return 4 to 85
            "IW" -> return 4 to side(p1, 50)
            "ST", "CF", "CTR", "ATT", "F", "FW",
            "FC", "STRIKER", "FORWARD", "POACHER",
            "CENTREFORWARD", "CENTERFORWARD", "TARGETMAN", "FALSE9" ->
                return 5 to side(p1, 50)
            "LF", "FL" -> return 5 to 15
            "RF", "FR" -> return 5 to 85
            "SS", "S9", "CF2", "SHADOW" -> return 4 to 50
            "LEFT" -> return when (p1) {
                "BACK", "FULLBACK", "FULL", "FB" -> 1 to 5
                "WING", "WINGER" -> 4 to 5
                "FORWARD" -> 5 to 15
                else -> 3 to 10
            }
            "RIGHT" -> return when (p1) {
                "BACK", "FULLBACK", "FULL", "FB" -> 1 to 95
                "WING", "WINGER" -> 4 to 95
                "FORWARD" -> 5 to 85
                else -> 3 to 90
            }
            "CENTER", "CENTRE", "CENTRAL" -> return when (p1) {
                "BACK", "DEFENDER", "CB" -> 1 to 50
                "FORWARD", "STRIKER" -> 5 to 50
                else -> 3 to 50
            }
            "DEFENSIVE" -> {
                val row = if (p1 == "MIDFIELDER" || p1 == "MID" || p1 == "MIDFIELD" || p1.isEmpty()) 2 else 1
                return row to 50
            }
            "ATTACKING" -> return 4 to side(p1, 50)
            "WINGER", "WING" -> return 4 to side(p1, 50)
            "DEFENCE", "DEFENSE" -> return 1 to side(p1, 50)
        }
        val up = clean
        if (up.contains("GOAL") || up.contains("KEEPER") || up.contains(" GK")) return 0 to 50
        if (up.contains("SWEEP") || up.contains("LIBERO")) return 1 to 50
        if (up.contains("BACK") || up.contains("DEFENDER") || up.contains("FULLBACK")) {
            return 1 to if (up.contains("LEFT")) 5 else if (up.contains("RIGHT")) 95 else 50
        }
        if (up.contains("DEFENSIVE") || up.contains("HOLDING") || up.contains("ANCHOR") || up.contains("PIVOT")) {
            return 2 to 50
        }
        if (up.contains("FORWARD") || up.contains("STRIKER") || up.contains("ATTACKER")) {
            return 5 to if (up.contains("LEFT")) 15 else if (up.contains("RIGHT")) 85 else 50
        }
        if (up.contains("ATTACK")) {
            return 4 to if (up.contains("LEFT")) 5 else if (up.contains("RIGHT")) 95 else 50
        }
        if (up.contains("WING")) {
            return 4 to if (up.contains("LEFT")) 5 else if (up.contains("RIGHT")) 95 else 50
        }
        if (up.contains("MID")) {
            return 3 to if (up.contains("LEFT")) 10 else if (up.contains("RIGHT")) 90 else 50
        }
        return 3 to 50
    }

    // ---- goal / substitution markers (pitch_player_chip rules) ----

    /** How many goals the feed credits to [player] (name matching). */
    fun goalsScored(player: PlayingXiPlayer, goals: List<DetailGoal>): Int {
        var count = 0
        for (g in goals) {
            if (g.player.isNotBlank() && nameMatch(g.player, player.name)) count++
        }
        return count
    }

    /** The substitution that took [player] off, if any (first match). */
    fun subbedOff(player: PlayingXiPlayer, subs: List<DetailSubstitution>): DetailSubstitution? {
        for (s in subs) {
            if (nameMatch(s.playerOut, player.name)) return s
        }
        return null
    }

    /**
     * Mirror of pitch_name_match(): normalised equality, containment,
     * shared token (>=3 chars), or last-name match. The PHP version
     * transliterates via iconv; here diacritics are stripped with
     * java.text.Normalizer, which covers the same accented names.
     */
    fun nameMatch(a: String, b: String): Boolean {
        val na = normalizeName(a)
        val nb = normalizeName(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.contains(nb) || nb.contains(na)) return true
        val ta = na.split(" ").filter { it.length >= 3 }
        val tb = nb.split(" ").filter { it.length >= 3 }
        for (t in ta) {
            for (u in tb) {
                if (t == u || t.contains(u) || u.contains(t)) return true
            }
        }
        val la = na.split(" ").lastOrNull().orEmpty()
        val lb = nb.split(" ").lastOrNull().orEmpty()
        if (la.length >= 3 && lb.length >= 3 && (la == lb || la.contains(lb) || lb.contains(la))) {
            return true
        }
        return false
    }

    private fun normalizeName(s: String): String {
        val lower = s.lowercase()
        val stripped = try {
            val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
            decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        } catch (_: Exception) {
            lower
        }
        return stripped.replace(Regex("[^a-z0-9\\s]"), "")
            .replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Mirror of the list-view role_kind() in render_playing_xi():
     * allrounder / keeper / bowler / batsman, else "". Order
     * matters: all-rounder first, keeper before bowler/batsman.
     */
    fun roleKind(role: String?): String {
        val r = (role ?: "").lowercase()
        if (r.isEmpty()) return ""
        if (r.contains("all") || r.contains("rounder")) return "allrounder"
        if (r.contains("wk") || r.contains("keep")) return "keeper"
        if (r.contains("bowl") || r.contains("spin") || r.contains("fast") ||
            r.contains("pacer") || r.contains("seam") || r.contains("swing")
        ) return "bowler"
        if (r.contains("bat") || r.contains("open")) return "batsman"
        return ""
    }

    /**
     * Mirror of the list-view role_label() in render_playing_xi():
     * AR / Fast / Spin / Bowl / Open / Bat / WK, else the first word
     * (max 5 chars), else "".
     */
    fun roleLabel(role: String?): String {
        val r = (role ?: "").lowercase()
        if (r.contains("all") || r.contains("rounder")) return "AR"
        if (r.contains("fast") || r.contains("pacer")) return "Fast"
        if (r.contains("spin")) return "Spin"
        if (r.contains("bowl")) return "Bowl"
        if (r.contains("open")) return "Open"
        if (r.contains("bat")) return "Bat"
        if (r.contains("wk") || r.contains("keep")) return "WK"
        val first = (role ?: "").split(" ").firstOrNull().orEmpty()
        return if (first.isNotEmpty()) first.take(5) else ""
    }
}
