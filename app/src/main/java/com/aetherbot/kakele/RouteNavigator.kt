package com.aetherbot.kakele

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * v133: Módulo dedicado de Movimentação de Precisão do CaveBot:
 * 1) Trilha SQM-a-SQM (Breadcrumb Grid) + A* em memória com mapa de obstáculos aprendidos
 * 2) Hold contínuo no D-Pad auto-calibrado separadamente para Hur ON e Hur OFF
 * 3) Telemetria de Rota em CSV para diagnóstico de velocidade (SQM/s) e desvios
 */
class RouteNavigator {

    data class GridTile(val x: Int, val y: Int, val z: Int)

    data class NavStep(
        val dir: String,
        val straightSqms: Int,
        val pathLen: Int,
        val onTrail: Boolean,
        val devFromTrail: Int
    )

    data class HoldPlan(
        val holdMs: Long,
        val waitMs: Long,
        val activeMsPerSqm: Float
    )

    data class TelemetrySample(
        val relMs: Long,
        val x: Int,
        val y: Int,
        val z: Int,
        val wpIdx: Int,
        val dir: String,
        val holdMs: Long,
        val msPerSqm: Int,
        val devFromTrail: Int,
        val note: String
    )

    private val walkableTiles = HashSet<GridTile>(512)
    private val blockedTiles = HashMap<GridTile, Long>(64)

    // Calibração separada de velocidade (ms por SQM) com Hur desligado vs Hur ligado
    var msPerSqmNormal: Float = 132f
        private set
    var msPerSqmHur: Float = 94f
        private set

    // Telemetria em anel (últimos 400 passos — ~3 a 5 minutos de volta)
    private val telemetry = ArrayDeque<TelemetrySample>(400)
    private var telemetryStartMs: Long = 0L
    private val maxTelemetrySamples = 400

    fun clearAll() {
        walkableTiles.clear()
        blockedTiles.clear()
    }

    fun resetSpeedCalibration() {
        msPerSqmNormal = 132f
        msPerSqmHur = 94f
    }

    /**
     * Carrega a rota gravada e interpola todos os SQMs intermediários (Bresenham)
     * como "chão garantido" (Breadcrumb Grid).
     */
    fun loadRouteBreadcrumbs(waypoints: List<GridTile>) {
        walkableTiles.clear()
        blockedTiles.clear()
        if (waypoints.isEmpty()) return

        for (i in waypoints.indices) {
            val a = waypoints[i]
            walkableTiles.add(a)
            if (i + 1 < waypoints.size) {
                val b = waypoints[i + 1]
                if (a.z == b.z) {
                    val manhattan = abs(b.x - a.x) + abs(b.y - a.y)
                    if (manhattan in 2..24) {
                        addBresenhamLine(a.x, a.y, b.x, b.y, a.z)
                    }
                }
            }
        }
    }

    private fun addBresenhamLine(x0: Int, y0: Int, x1: Int, y1: Int, z: Int) {
        var cx = x0
        var cy = y0
        val dx = abs(x1 - x0)
        val dy = abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx - dy
        var guard = 0
        while (guard++ < 64) {
            walkableTiles.add(GridTile(cx, cy, z))
            if (cx == x1 && cy == y1) break
            val e2 = err * 2
            if (e2 > -dy) {
                err -= dy
                cx += sx
            }
            if (e2 < dx) {
                err += dx
                cy += sy
            }
        }
    }

    fun markWalkable(x: Int, y: Int, z: Int) {
        val t = GridTile(x, y, z)
        walkableTiles.add(t)
        blockedTiles.remove(t)
    }

    fun markBlocked(x: Int, y: Int, z: Int, nowMs: Long, ttlMs: Long = 20_000L) {
        blockedTiles[GridTile(x, y, z)] = nowMs + ttlMs
    }

    fun markBlockedInDir(curX: Int, curY: Int, curZ: Int, dir: String, nowMs: Long, ttlMs: Long = 20_000L) {
        val (nx, ny) = neighborOf(curX, curY, dir)
        markBlocked(nx, ny, curZ, nowMs, ttlMs)
    }

    fun isBlocked(x: Int, y: Int, z: Int, nowMs: Long): Boolean {
        val exp = blockedTiles[GridTile(x, y, z)] ?: return false
        if (exp <= nowMs) {
            blockedTiles.remove(GridTile(x, y, z))
            return false
        }
        return true
    }

    fun isWalkableBreadcrumb(x: Int, y: Int, z: Int): Boolean =
        walkableTiles.contains(GridTile(x, y, z))

    fun distanceToTrail(x: Int, y: Int, z: Int): Int {
        if (walkableTiles.isEmpty()) return 0
        if (walkableTiles.contains(GridTile(x, y, z))) return 0
        var best = Int.MAX_VALUE
        for (t in walkableTiles) {
            if (t.z != z) continue
            val d = abs(t.x - x) + abs(t.y - y)
            if (d < best) {
                best = d
                if (best <= 1) return best
            }
        }
        return if (best == Int.MAX_VALUE) 0 else best
    }

    /**
     * Calcula o próximo passo ótimo usando A* na grade 4-direções (U/D/L/R):
     * - Prioriza fortemente pisar na trilha gravada (custo 10 vs 16 fora da trilha vs 38 fora da caixa da rota)
     * - Evita automaticamente obstáculos aprendidos (paredes/cercas onde travou)
     * - Conta exatamente quantos SQMs seguidos o caminho planejado anda reto na mesma direção (`straightSqms`),
     *   permitindo Hold contínuo sem jamais varar esquinas!
     */
    fun computeStep(
        curX: Int,
        curY: Int,
        curZ: Int,
        targetX: Int,
        targetY: Int,
        targetZ: Int,
        nowMs: Long,
        maxNodes: Int = 480
    ): NavStep? {
        if (curZ != targetZ) return null
        if (curX == targetX && curY == targetY) return null

        if (blockedTiles.isNotEmpty()) {
            val it = blockedTiles.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value <= nowMs) it.remove()
            }
        }

        var boxMinX = min(curX, targetX)
        var boxMaxX = max(curX, targetX)
        var boxMinY = min(curY, targetY)
        var boxMaxY = max(curY, targetY)
        var hasBox = false
        for (t in walkableTiles) {
            if (t.z != curZ) continue
            if (abs(t.x - curX) <= 35 && abs(t.y - curY) <= 35) {
                if (!hasBox) {
                    boxMinX = t.x; boxMaxX = t.x
                    boxMinY = t.y; boxMaxY = t.y
                    hasBox = true
                } else {
                    if (t.x < boxMinX) boxMinX = t.x
                    if (t.x > boxMaxX) boxMaxX = t.x
                    if (t.y < boxMinY) boxMinY = t.y
                    if (t.y > boxMaxY) boxMaxY = t.y
                }
            }
        }
        val searchMinX = min(curX, targetX) - 10
        val searchMaxX = max(curX, targetX) + 10
        val searchMinY = min(curY, targetY) - 10
        val searchMaxY = max(curY, targetY) + 10

        class Node(val x: Int, val y: Int, val g: Int, val f: Int, val dirIdx: Int = -1) : Comparable<Node> {
            override fun compareTo(other: Node): Int = this.f.compareTo(other.f)
        }

        fun pack(x: Int, y: Int): Long = (x.toLong() shl 32) xor (y.toLong() and 0xFFFFFFFFL)

        val startKey = pack(curX, curY)
        val goalKey = pack(targetX, targetY)

        val open = PriorityQueue<Node>()
        val gScore = HashMap<Long, Int>(256)
        val cameFrom = HashMap<Long, Long>(256)
        val closed = HashSet<Long>(256)

        gScore[startKey] = 0
        open.add(Node(curX, curY, 0, (abs(targetX - curX) + abs(targetY - curY)) * 10))

        var expanded = 0
        var reachedKey = -1L
        var bestFallbackKey = -1L
        var bestFallbackH = Int.MAX_VALUE

        val dirsX = intArrayOf(1, -1, 0, 0)
        val dirsY = intArrayOf(0, 0, 1, -1)

        while (open.isNotEmpty() && expanded < maxNodes) {
            val cur = open.poll() ?: break
            val ck = pack(cur.x, cur.y)
            if (closed.contains(ck)) continue
            closed.add(ck)
            expanded++

            if (ck == goalKey) {
                reachedKey = ck
                break
            }

            val hCur = abs(targetX - cur.x) + abs(targetY - cur.y)
            if (ck != startKey && hCur < bestFallbackH) {
                bestFallbackH = hCur
                bestFallbackKey = ck
            }

            for (i in 0 until 4) {
                val nx = cur.x + dirsX[i]
                val ny = cur.y + dirsY[i]
                if (nx < searchMinX || nx > searchMaxX || ny < searchMinY || ny > searchMaxY) continue
                val nk = pack(nx, ny)
                if (closed.contains(nk)) continue

                val tile = GridTile(nx, ny, curZ)
                if (blockedTiles.containsKey(tile)) continue

                val stepCost = when {
                    walkableTiles.contains(tile) -> 10
                    !hasBox || (nx in (boxMinX - 1)..(boxMaxX + 1) && ny in (boxMinY - 1)..(boxMaxY + 1)) -> 16
                    else -> 38
                }
                // v138: Penalidade firme de curva (+8) vence a escadinha do Bresenham (10 vs 16)
                // e agrupa retas longas limpas (ex.: R x6 em vez de R x1, D x1, R x1),
                // mantendo o boneco na velocidade real de corrida!
                val turnPenalty = if (cur.dirIdx >= 0 && cur.dirIdx != i) 8 else 0
                val tentativeG = cur.g + stepCost + turnPenalty
                val prevG = gScore[nk]
                if (prevG == null || tentativeG < prevG) {
                    gScore[nk] = tentativeG
                    cameFrom[nk] = ck
                    val h = (abs(targetX - nx) + abs(targetY - ny)) * 10
                    open.add(Node(nx, ny, tentativeG, tentativeG + h, i))
                }
            }
        }

        val endKey = if (reachedKey != -1L) reachedKey else bestFallbackKey
        if (endKey == -1L || endKey == startKey) return null

        val path = ArrayList<Long>(32)
        var trace = endKey
        var guard = 0
        while (trace != startKey && guard++ < 512) {
            path.add(trace)
            trace = cameFrom[trace] ?: return null
        }
        if (path.isEmpty()) return null
        path.reverse()

        fun unpackX(k: Long): Int = (k shr 32).toInt()
        fun unpackY(k: Long): Int = k.toInt()

        val firstX = unpackX(path[0])
        val firstY = unpackY(path[0])
        val firstDir = dirBetween(curX, curY, firstX, firstY) ?: return null

        var straight = 1
        var px = firstX
        var py = firstY
        for (i in 1 until path.size) {
            val nx = unpackX(path[i])
            val ny = unpackY(path[i])
            val d = dirBetween(px, py, nx, ny)
            if (d == firstDir) {
                straight++
                px = nx
                py = ny
            } else {
                break
            }
        }

        val dev = distanceToTrail(curX, curY, curZ)
        return NavStep(
            dir = firstDir,
            straightSqms = straight,
            pathLen = path.size,
            onTrail = walkableTiles.contains(GridTile(firstX, firstY, curZ)),
            devFromTrail = dev
        )
    }

    /**
     * Auto-calibra a velocidade real do personagem (ms/SQM) separadamente para Hur ON e Hur OFF.
     */
    fun recordStrideSample(holdMs: Long, sqmsMoved: Int, hurActive: Boolean) {
        if (holdMs < 75L || sqmsMoved !in 1..16) return
        val sample = (holdMs.toFloat() / sqmsMoved.toFloat()).coerceIn(45f, 260f)
        if (hurActive) {
            msPerSqmHur = (msPerSqmHur * 0.65f + sample * 0.35f).coerceIn(45f, 220f)
        } else {
            msPerSqmNormal = (msPerSqmNormal * 0.65f + sample * 0.35f).coerceIn(55f, 260f)
        }
    }

    fun getActiveMsPerSqm(hurActive: Boolean): Float =
        if (hurActive) msPerSqmHur else msPerSqmNormal

    /**
     * Calcula a duração ideal de Hold Contínuo no D-Pad para andar na velocidade real do personagem
     * sem pausas entre SQMs nas retas e sem varar esquinas!
     */
    fun computeContinuousHold(
        straightSqms: Int,
        hurActive: Boolean,
        autoAtkEnabled: Boolean,
        sameCoordHits: Int
    ): HoldPlan {
        val msPerSqm = getActiveMsPerSqm(hurActive)
        val sameTileBoost = if (sameCoordHits in 1..2) 22L else 0L
        // v137: Hold contínuo rápido (velocidade real do personagem, sem pausas longas entre SQMs!)
        val maxRunSqms = if (autoAtkEnabled) 7 else 10
        val maxSprintMs = if (autoAtkEnabled) 880L else 1200L

        val holdMs = when {
            straightSqms >= 3 -> {
                val runSqms = (straightSqms.coerceAtMost(maxRunSqms).toFloat() - 0.15f).coerceAtLeast(2.2f)
                (runSqms * msPerSqm).toLong().coerceIn(185L, maxSprintMs)
            }
            straightSqms == 2 -> {
                (msPerSqm * 1.80f).toLong().coerceIn(145L, 340L)
            }
            else -> {
                ((msPerSqm * 0.92f).toLong().coerceIn(85L, 128L) + sameTileBoost).coerceAtMost(150L)
            }
        }

        // Pausa enxuta após o Hold (a captura de tela + OCR já absorve o tempo natural de leitura)
        val tailGapMs = when {
            straightSqms >= 3 -> 15L
            straightSqms == 2 -> 25L
            else -> 35L
        }
        return HoldPlan(holdMs = holdMs, waitMs = holdMs + tailGapMs, activeMsPerSqm = msPerSqm)
    }

    // -------------------------------------------------------------------------
    // TELEMETRIA DE ROTA (CSV + Resumo em tempo real)
    // -------------------------------------------------------------------------

    fun resetTelemetry(nowMs: Long) {
        telemetry.clear()
        telemetryStartMs = nowMs
    }

    fun recordTelemetry(
        nowMs: Long,
        x: Int,
        y: Int,
        z: Int,
        wpIdx: Int,
        dir: String,
        holdMs: Long,
        msPerSqm: Float,
        devFromTrail: Int,
        note: String = ""
    ) {
        if (telemetryStartMs == 0L) telemetryStartMs = nowMs
        if (telemetry.size >= maxTelemetrySamples) {
            telemetry.removeFirst()
        }
        telemetry.addLast(
            TelemetrySample(
                relMs = (nowMs - telemetryStartMs).coerceAtLeast(0L),
                x = x,
                y = y,
                z = z,
                wpIdx = wpIdx,
                dir = dir,
                holdMs = holdMs,
                msPerSqm = msPerSqm.toInt(),
                devFromTrail = devFromTrail,
                note = note.replace(",", ";")
            )
        )
    }

    fun telemetryCount(): Int = telemetry.size

    fun telemetrySummary(): String {
        if (telemetry.isEmpty()) return "Sem dados de telemetria ainda (ligue Waypoints e ande alguns segundos)."
        val n = telemetry.size
        val avgDev = telemetry.sumOf { it.devFromTrail }.toFloat() / n.toFloat()
        val maxDev = telemetry.maxOf { it.devFromTrail }
        val avgMs = telemetry.sumOf { it.msPerSqm }.toFloat() / n.toFloat()
        val sqmPerSec = if (avgMs > 1f) (1000f / avgMs) else 0f
        val sqmStr = String.format(java.util.Locale.US, "%.1f", sqmPerSec)
        val devStr = String.format(java.util.Locale.US, "%.1f", avgDev)
        return "$n passos | ${sqmStr} SQM/s | desvio méd $devStr (máx $maxDev) | Hur ${msPerSqmHur.toInt()}ms / Norm ${msPerSqmNormal.toInt()}ms"
    }

    fun exportTelemetryCsv(): String {
        val sb = StringBuilder(telemetry.size * 48 + 96)
        sb.append("# AetherBot Telemetria: ").append(telemetrySummary()).append('\n')
        sb.append("ms,x,y,z,wp,dir,hold_ms,ms_per_sqm,dev_trail,note\n")
        for (s in telemetry) {
            sb.append(s.relMs).append(',')
                .append(s.x).append(',')
                .append(s.y).append(',')
                .append(s.z).append(',')
                .append(s.wpIdx).append(',')
                .append(s.dir).append(',')
                .append(s.holdMs).append(',')
                .append(s.msPerSqm).append(',')
                .append(s.devFromTrail).append(',')
                .append(s.note).append('\n')
        }
        return sb.toString()
    }

    companion object {
        fun neighborOf(x: Int, y: Int, dir: String): Pair<Int, Int> = when (dir) {
            "R" -> (x + 1) to y
            "L" -> (x - 1) to y
            "D" -> x to (y + 1)
            "U" -> x to (y - 1)
            else -> x to y
        }

        fun dirBetween(x0: Int, y0: Int, x1: Int, y1: Int): String? = when {
            x1 == x0 + 1 && y1 == y0 -> "R"
            x1 == x0 - 1 && y1 == y0 -> "L"
            y1 == y0 + 1 && x1 == x0 -> "D"
            y1 == y0 - 1 && x1 == x0 -> "U"
            else -> null
        }
    }
}
