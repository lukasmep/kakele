package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Typeface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class BestiaryEngine(
    private val onTap: (x: Float, y: Float, durationMs: Long) -> Unit,
    private val onKillCountUpdated: (current: Int, goal: Int) -> Unit,
    private val onGoalReached: () -> Unit,
    private val onStatusChanged: (status: String) -> Unit,
    private val onHurStatusChanged: (status: String) -> Unit = {},
    private val onAtkSStatusChanged: (status: String) -> Unit = {},
    private val onTaskKill: (taskKey: String) -> Unit = {},
    private val onVitalsUpdated: (hpPct: Int, mpPct: Int) -> Unit = { _, _ -> },
    private val onLowHpAlert: () -> Unit = {},
    private val onButtonRelocated: (key: String, x: Float, y: Float) -> Unit = { _, _, _ -> },
    private val onDrag: (x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) -> Unit = { _, _, _, _, _ -> }
) {

    enum class State { IDLE, HUNTING, PATROL }
    enum class ChaseState { RED, BLUE, GRAY, HIDDEN }

    private data class PigTarget(
        val x: Float,
        val y: Float,
        val dist: Float,
        val isLocked: Boolean,
        val behindFence: Boolean
    )

    internal data class AnyTarget(
        val x: Float,
        val y: Float,
        val dist: Float,
        val isLocked: Boolean
    )

    private data class IgnoredSpot(
        val x: Float,
        val y: Float,
        val untilMs: Long
    )

    data class MinimapWaypoint(
        val label: String,
        val tpl: IntArray = IntArray(0),
        val wx: Float = 0f,      // coordenada X exata do jogo (ou relativa legada)
        val wy: Float = 0f,      // coordenada Y exata do jogo (ou relativa legada)
        val hasCoords: Boolean = true,
        val wz: Int = 0,         // andar Z exato lido da janela Mapa
        val isGlobalCoord: Boolean = true
    )

    data class MapaRect(
        val cLeft: Int,
        val cTop: Int,
        val cRight: Int,
        val cBot: Int,
        val winLeft: Int,
        val winTop: Int,
        val winRight: Int,
        val winBottom: Int
    ) {
        val width: Int get() = cRight - cLeft
        val height: Int get() = cBot - cTop
        val centerX: Float get() = (cLeft + cRight) * 0.5f
        val centerY: Float get() = (cTop + cBot) * 0.5f
    }

    data class WorldCoord(
        val x: Int,
        val y: Int,
        val z: Int
    )

    var isRunning = false
    @Volatile
    private var pausedFlag = false
    val isPaused: Boolean
        get() = pausedFlag
    var isAutoHurEnabled = false
    var isAutoAtkSEnabled = false
    var isAutoAtkEnabled = false
    private var waypointsEnabledFlag = false
    val isWaypointsEnabled: Boolean
        get() = waypointsEnabledFlag

    // Módulo Healing (HP + Mana — sem Food)
    var isHealSpellEnabled = false
    var healSpellThreshold = 75
    var isHpPotEnabled = false
    var hpPotThreshold = 50
    var isMpPotEnabled = false
    var mpPotThreshold = 45
    var isLowHpAlertEnabled = true
    var lowHpAlertThreshold = 30

    var currentState = State.IDLE
    var killGoal = 10
    var currentKills = 0

    // Pontos calibrados (salvos permanentemente no BotService via SharedPreferences)
    var attackButton = PointF(0f, 0f)
    var chaseButton = PointF(0f, 0f)
    var hurButton = PointF(0f, 0f)
    var atkSButton = PointF(0f, 0f)
    var healSpellButton = PointF(0f, 0f)
    var hpPotButton = PointF(0f, 0f)
    var mpPotButton = PointF(0f, 0f)
    var touchpadCenter = PointF(0f, 0f)
    var minimapCenter = PointF(0f, 0f)

    // Área atual do HUD flutuante na tela (evita cliques do bot em cima do próprio painel)
    @Volatile private var hudLeft = 0f
    @Volatile private var hudTop = 0f
    @Volatile private var hudRight = 0f
    @Volatile private var hudBottom = 0f

    fun setHudRect(left: Float, top: Float, right: Float, bottom: Float) {
        hudLeft = left
        hudTop = top
        hudRight = right
        hudBottom = bottom
    }

    // Área detectada da janela "Mapa" do Kakele (excluída dos cliques de Auto Atk / Bestiário)
    @Volatile private var mapaWinLeft = 0f
    @Volatile private var mapaWinTop = 0f
    @Volatile private var mapaWinRight = 0f
    @Volatile private var mapaWinBottom = 0f
    private var lastMapaSeenTime = 0L

    // Filtro temporal anti-glitch para leitura OCR de (X, Y, Z)
    private var lastValidCoord: WorldCoord? = null
    private var lastValidCoordTime = 0L
    private var pendingGlitchCoord: WorldCoord? = null
    private var pendingGlitchTapTime: Long = -1L
    @Volatile var lastOcrRawDebug: String = ""
    private val mlKitRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    // Reconhecimento por imagem (12x12 pixels do miolo do ícone)
    private val iconTemplates = mutableMapOf<String, IntArray>()
    private val lastTemplateScanTime = mutableMapOf<String, Long>()
    private val templateGrid = 12
    private val templateScanCooldownMs = 2200L

    private var lastTapTime = 0L
    private var lastLockTapTime = 0L
    private var lastChaseTapTime = 0L
    private var chaseTapAttempts = 0
    private var chaseRetryBlockedUntil = 0L
    private var topLeftOnlySince = 0L
    private var lastPatrolTapTime = 0L
    private var lastActionTime = 0L
    private var lastCaptchaTapTime = 0L

    // Cooldowns de Healing & Poções
    private var lastHealSpellTime = 0L
    private var lastHpPotTime = 0L
    private var lastMpPotTime = 0L
    private var lastLowHpAlertTime = 0L
    private var lastReportedHp = -1
    private var lastReportedMp = -1
    private val healSpellCooldownMs = 1900L
    private val potionCooldownMs = 1300L
    private val lowHpAlertCooldownMs = 4000L

    // Controle do Auto-Hur (espera até faltar ~1s para renovar, nunca spamma)
    private var lastHurCastTime = 0L
    private var lastHurUiText = ""
    var hurDurationMs = 24000L

    // Controle do Auto-AtkS (mesma lógica segura sem spam)
    private var lastAtkSCastTime = 0L
    private var lastAtkSUiText = ""
    private val atkSDurationMs = 24000L

    // Cooldown global entre magias (evita "Você está exausto.")
    private var lastAnySpellCastTime = 0L
    // v124: CD global real de buffs no Kakele (1.5s) para o Enfurecer Peq. (2s) NUNCA travar os buffs de 3m!
    private val spellGlobalCooldownMs = 1200L
    private var lastHudCoverWarnTime = 0L

    // v119: Combo Ataque (Pequena Adrenalina + Fúria Leve + Sanguessuga de Saúde)
    // Todas duram 3 minutos (180s) e renovam quando faltam 5s (175s) para nunca acabar mesmo com CD global!
    var isComboAtkEnabled: Boolean = false
    var comboAtkSpeedButton = PointF(0f, 0f) // Pequena Adrenalina (Attack Speed, 40 vida, 3 min)
    var comboDmgButton = PointF(0f, 0f)      // Fúria Leve (Dano +40%, 30 vida, 3 min)
    var comboLeechButton = PointF(0f, 0f)    // Sanguessuga de Saúde (Roubo de vida, 100 vida, 3 min)
    private var lastComboAtkSpeedTime = 0L
    private var lastComboDmgTime = 0L
    private var lastComboLeechTime = 0L
    private val comboBuffRenewMs = 175_000L  // 180s - 5s = 175s (folga p/ CD global de 2.3s sem deixar acabar!)
    var onComboStatusChanged: ((String) -> Unit)? = null
    private var lastComboUiText = ""

    fun setComboAtk(enabled: Boolean) {
        isComboAtkEnabled = enabled
        if (enabled) {
            lastComboAtkSpeedTime = 0L
            lastComboDmgTime = 0L
            lastComboLeechTime = 0L
            emitComboStatus("Combo: ON")
        } else {
            emitComboStatus("Combo: OFF")
        }
    }

    private fun emitComboStatus(text: String) {
        if (text != lastComboUiText) {
            lastComboUiText = text
            onComboStatusChanged?.invoke(text)
        }
    }

    private fun checkAndRenewComboAtk(frame: Bitmap, now: Long): Boolean {
        val hasAs = comboAtkSpeedButton.x > 0f && comboAtkSpeedButton.y > 0f
        val hasDmg = comboDmgButton.x > 0f && comboDmgButton.y > 0f
        val hasLeech = comboLeechButton.x > 0f && comboLeechButton.y > 0f
        if (!hasAs && !hasDmg && !hasLeech) {
            emitComboStatus("Calibre")
            return false
        }

        val asElapsed = now - lastComboAtkSpeedTime
        val dmgElapsed = now - lastComboDmgTime
        val leechElapsed = now - lastComboLeechTime
        val needAs = hasAs && (lastComboAtkSpeedTime == 0L || asElapsed >= comboBuffRenewMs)
        val needDmg = hasDmg && (lastComboDmgTime == 0L || dmgElapsed >= comboBuffRenewMs)
        val needLeech = hasLeech && (lastComboLeechTime == 0L || leechElapsed >= comboBuffRenewMs)

        if (!needAs && !needDmg && !needLeech) {
            val remAs = if (hasAs) ((comboBuffRenewMs - asElapsed + 999L) / 1000L).coerceAtLeast(1L) else 0L
            val remDmg = if (hasDmg) ((comboBuffRenewMs - dmgElapsed + 999L) / 1000L).coerceAtLeast(1L) else 0L
            val remLeech = if (hasLeech) ((comboBuffRenewMs - leechElapsed + 999L) / 1000L).coerceAtLeast(1L) else 0L
            val minRem = listOfNotNull(
                if (hasAs) remAs else null,
                if (hasDmg) remDmg else null,
                if (hasLeech) remLeech else null
            ).minOrNull() ?: 0L
            emitComboStatus("${minRem}s")
            return false
        }

        // Enquanto aguarda o CD global de 2.3s, retorna false para NÃO atrapalhar combate, cura ou rota!
        if (now - lastAnySpellCastTime < spellGlobalCooldownMs) {
            emitComboStatus("CD...")
            return false
        }

        if ((now - lastTapTime) < 100L) return false

        // Renova na ordem: Pequena Adrenalina -> Fúria Leve -> Sanguessuga de Saúde (2.3s entre cada uma)
        if (needAs) {
            tapUiButton(now, comboAtkSpeedButton.x, comboAtkSpeedButton.y)
            lastComboAtkSpeedTime = now
            lastAnySpellCastTime = now
            emitComboStatus("Adren. 175s")
            onStatusChanged("⚔ Combo: Pequena Adrenalina renovada (3m)")
            return true
        }
        if (needDmg) {
            tapUiButton(now, comboDmgButton.x, comboDmgButton.y)
            lastComboDmgTime = now
            lastAnySpellCastTime = now
            emitComboStatus("Fúria 175s")
            onStatusChanged("⚔ Combo: Fúria Leve renovada (3m)")
            return true
        }
        if (needLeech) {
            tapUiButton(now, comboLeechButton.x, comboLeechButton.y)
            lastComboLeechTime = now
            lastAnySpellCastTime = now
            emitComboStatus("Sanguessuga 175s")
            onStatusChanged("🩸 Combo: Sanguessuga de Saúde renovada (3m)")
            return true
        }
        return false
    }

    // v94: integração das magias da aba Magia (inclui gatilho por quantidade de mobs)
    var hasMobSpellEnabled: Boolean = false
    var onProcessCustomSpells: ((frame: Bitmap, now: Long, monsterCount: Int) -> Boolean)? = null

    // v128: Retorna TRUE se o Hur (Aceleração) está ligado, calibrado e na hora de renovar!
    fun isHurDue(now: Long): Boolean {
        if (!isAutoHurEnabled) return false
        if (hurButton.x <= 0f || hurButton.y <= 0f) return false
        return lastHurCastTime == 0L || (now - lastHurCastTime) >= hurDurationMs
    }

    // v124: Retorna TRUE se algum buff do Combo Ataque já está vencido/aguardando renovação
    fun isComboBuffDue(now: Long): Boolean {
        if (!isComboAtkEnabled) return false
        val hasAs = comboAtkSpeedButton.x > 0f && comboAtkSpeedButton.y > 0f
        val hasDmg = comboDmgButton.x > 0f && comboDmgButton.y > 0f
        val hasLeech = comboLeechButton.x > 0f && comboLeechButton.y > 0f
        val needAs = hasAs && (lastComboAtkSpeedTime == 0L || (now - lastComboAtkSpeedTime) >= comboBuffRenewMs)
        val needDmg = hasDmg && (lastComboDmgTime == 0L || (now - lastComboDmgTime) >= comboBuffRenewMs)
        val needLeech = hasLeech && (lastComboLeechTime == 0L || (now - lastComboLeechTime) >= comboBuffRenewMs)
        return needAs || needDmg || needLeech
    }

    // v124: Buffs de tempo não ficam bloqueados por toques rápidos de alvo/andar (só exigem 100ms desde o último toque)
    fun canCastGlobalSpell(now: Long): Boolean =
        (now - lastAnySpellCastTime) >= spellGlobalCooldownMs && (now - lastTapTime) >= 100L

    private var purpleBotPeakLum: Float = 0f
    private var purplePeakAnchorX: Float = -1f
    private var purplePeakAnchorY: Float = -1f

    // v136: Cooldown mais ágil (1.15s) para disparar Enfurecer assim que ficar pronto sem demora!
    fun canCastMobSpell(now: Long): Boolean =
        (now - lastAnySpellCastTime) >= 1150L && (now - lastTapTime) >= 80L

    /**
     * v122: Detecta com precisão o fim da cortina escura de cooldown do Enfurecer Pequeno (que desce de cima para baixo):
     * - Auto-centraliza no ícone roxo (tolera calibração levemente deslocada)
     * - Memoriza o brilho máximo da faixa inferior do botão pronto (purpleBotPeakLum)
     * - Só retorna TRUE quando a faixa inferior clareia >= 94.5% do pico (evita clique cedo / "Você está exausto."!)
     */
    fun isPurpleSpellReady(frame: Bitmap, pt: PointF): Boolean {
        val w = frame.width
        val h = frame.height
        if (w < 200 || h < 200) return false

        // Reseta o pico aprendido se o usuário recalibrou o botão para outra posição
        if (purplePeakAnchorX < 0f || abs(pt.x - purplePeakAnchorX) > 25f || abs(pt.y - purplePeakAnchorY) > 25f) {
            purpleBotPeakLum = 0f
            purplePeakAnchorX = pt.x
            purplePeakAnchorY = pt.y
        }

        val baseCx = pt.x.toInt().coerceIn(0, w - 1)
        val baseCy = pt.y.toInt().coerceIn(0, h - 1)
        val findRad = (h * 0.045f).toInt().coerceIn(12, 42)
        val findStep = (h / 240).coerceIn(2, 5)

        // 1) Auto-centraliza nos pixels roxos do ícone dentro da área calibrada
        var pSumX = 0L
        var pSumY = 0L
        var pHits = 0
        var pTotal = 0
        var sy = (baseCy - findRad).coerceAtLeast(0)
        val syEnd = (baseCy + findRad).coerceAtMost(h - 1)
        val sxStart = (baseCx - findRad).coerceAtLeast(0)
        val sxEnd = (baseCx + findRad).coerceAtMost(w - 1)
        while (sy <= syEnd) {
            var sx = sxStart
            while (sx <= sxEnd) {
                val p = frame.getPixel(sx, sy)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r >= 75 && b >= 95 && (b - g) >= 22 && (r - g) >= 15) {
                    pSumX += sx
                    pSumY += sy
                    pHits++
                }
                pTotal++
                sx += findStep
            }
            sy += findStep
        }
        if (pTotal == 0 || (pHits.toFloat() / pTotal.toFloat()) < 0.04f) return false

        val cx = if (pHits >= 6) (pSumX / pHits).toInt().coerceIn(0, w - 1) else baseCx
        val cy = if (pHits >= 6) (pSumY / pHits).toInt().coerceIn(0, h - 1) else baseCy

        // 2) Mede a luminosidade da faixa SUPERIOR e INFERIOR dentro do botão (a cortina de cooldown limpa por último embaixo!)
        val radX = (h * 0.036f).toInt().coerceIn(8, 30)
        val radY = (h * 0.044f).toInt().coerceIn(10, 38)
        val step = (h / 260).coerceIn(2, 4)

        fun avgLum(y0: Int, y1: Int): Float {
            val ya = y0.coerceIn(0, h - 1)
            val yb = y1.coerceIn(ya, h - 1)
            val xa = (cx - radX).coerceAtLeast(0)
            val xb = (cx + radX).coerceAtMost(w - 1)
            var sum = 0L
            var cnt = 0
            var yy = ya
            while (yy <= yb) {
                var xx = xa
                while (xx <= xb) {
                    val p = frame.getPixel(xx, yy)
                    sum += (Color.red(p) + Color.green(p) + Color.blue(p))
                    cnt += 3
                    xx += step
                }
                yy += step
            }
            return if (cnt > 0) sum.toFloat() / cnt.toFloat() else 0f
        }

        val topLum = avgLum(cy - radY, cy - (radY * 0.15f).toInt())
        val botLum = avgLum(cy + (radY * 0.30f).toInt(), cy + radY)

        // v126: Remove comparação de pico entre biomas (grama clara 90 vs pedra escura 85 travava o disparo por 5-10s!).
        // A razão local instantânea botLum/topLum é >= 0.99 quando pronto e <= 0.87 em recarga em QUALQUER piso!
        val clearByRatio = topLum <= 1f || botLum >= topLum * 0.955f
        return botLum >= 70f && clearByRatio
    }

    fun markGlobalSpellCast(now: Long) {
        lastAnySpellCastTime = now
    }

    fun castExternalUiSpell(now: Long, x: Float, y: Float) {
        tapUiButton(now, x, y)
        lastAnySpellCastTime = now
    }

    // Retorno automático ao chiqueirinho pelo minimapa após 30s sem atacar porco
    private var lastPigAttackTime = 0L
    private val noPigReturnTimeoutMs = 30000L
    private var returnViaMapStep = 0
    private var returnViaMapTime = 0L

    // Controle de alvo do Bestiário: Porco
    private var hadLockedTarget = false
    private var confirmedRedBox = false
    private var lastLockedDist = Float.MAX_VALUE
    private var bestApproachDist = Float.MAX_VALUE
    private var lastProgressTime = 0L
    private var meleeSince = 0L
    private var noPigSince = 0L

    // Controle de alvo do Auto Atk (ataca todos os targets próximos)
    private var hadAnyLockedTarget = false
    private var lastAnyLockedDist = Float.MAX_VALUE
    private var bestAnyDist = Float.MAX_VALUE
    private var lastAnyProgressTime = 0L
    private var lastAutoAtkTapTime = 0L
    private var lastApproachWalkTime = 0L
    private var noAnyTargetSince = 0L
    private var idleSwordBlockedUntil = 0L
    private var lastAutoAtkClickX = 0f
    private var lastAutoAtkClickY = 0f
    private var lastAutoAtkClickTime = 0L

    // v126: Lista de criaturas ignoradas pelo nome no Auto Ataque (ex.: "Porco, Pombo") via Google ML Kit OCR
    @Volatile
    private var ignoredCreatureNames: List<String> = emptyList()
    private var lastLockedNameCheckTime = 0L
    private var lastLockedNameCheckX = 0f
    private var lastLockedNameCheckY = 0f

    fun setIgnoredCreatureNamesRaw(rawCsv: String) {
        val list = rawCsv.split(",", ";", "\n")
            .map { normalizeCreatureName(it) }
            .filter { it.length >= 2 }
            .distinct()
        ignoredCreatureNames = list
    }

    fun hasIgnoredCreatures(): Boolean = ignoredCreatureNames.isNotEmpty()

    private fun normalizeCreatureName(s: String): String {
        val noAccent = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
        return noAccent.lowercase()
            .replace('0', 'o')
            .replace('1', 'l')
            .replace(Regex("""[^a-z\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun levenshteinDist(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in a.indices) {
            cur[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                cur[j + 1] = minOf(cur[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            for (j in cur.indices) prev[j] = cur[j]
        }
        return prev[b.length]
    }

    internal fun isCreatureNameIgnored(rawOcr: String): Boolean {
        val list = ignoredCreatureNames
        if (list.isEmpty() || rawOcr.isBlank()) return false
        val norm = normalizeCreatureName(rawOcr)
        if (norm.length < 2) return false
        val words = norm.split(" ").filter { it.length >= 3 }
        for (ign in list) {
            if (norm.contains(ign)) return true
            if (ign.length >= 4 && norm.contains(ign.substring(0, ign.length - 1))) return true
            if (ign.length >= 4 && norm.contains(ign.substring(1))) return true
            val maxErr = if (ign.length >= 5) 2 else 1
            for (w in words) {
                if (abs(w.length - ign.length) <= 1 && levenshteinDist(w, ign) <= maxErr) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * v126: Lê o nome da criatura logo acima da barra de HP (ou acima da mira vermelha) usando Google ML Kit.
     * Só é chamado quando o usuário configurou criaturas para ignorar (ex.: "Porco, Pombo").
     */
    private class CachedNameEntry(val x: Float, val y: Float, val name: String, val ignored: Boolean, val untilMs: Long)
    private val cachedNameChecks = mutableListOf<CachedNameEntry>()

    /**
     * v130: Verifica se a barrinha de alvo selecionado no canto superior esquerdo (embaixo da espada) está visível.
     * Confirma que JÁ existe um alvo travado (impede o bot de clicar 2x no mesmo mob e cancelar o ataque!).
     */
    internal fun hasTopLeftTargetHud(frame: Bitmap): Boolean {
        val w = frame.width
        val h = frame.height
        if (w < 300 || h < 200) return false
        val x0 = (w * 0.114f).toInt()
        val x1 = (w * 0.205f).toInt()
        val y0 = (h * 0.192f).toInt()
        val y1 = (h * 0.242f).toInt()
        if (x1 - x0 < 16 || y1 - y0 < 8) return false
        // Se o HUD do bot estiver tampando essa região, não confia na leitura
        if (hudRight > hudLeft && hudBottom > hudTop &&
            hudLeft < x1.toFloat() && hudRight > x0.toFloat() && hudTop < y1.toFloat() && hudBottom > y0.toFloat()
        ) {
            return false
        }
        // v131: Exige a MOLDURA METÁLICA completa (borda superior + inferior >= 85%) + preenchimento interno >= 72%
        // + texto vermelho do nome >= 3% (zera 100% os falsos positivos de telhado/flor/baú que travavam "atacando alvo!"!)
        val stepX = ((x1 - x0) / 36).coerceAtLeast(2)
        val bandH = ((y1 - y0) / 3).coerceAtLeast(2)

        fun maxBorderFrac(ya: Int, yb: Int): Float {
            var best = 0f
            var y = ya
            while (y <= yb) {
                var hits = 0
                var tot = 0
                var x = x0
                while (x <= x1) {
                    val p = frame.getPixel(x, y)
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    tot++
                    if (r <= 95 && g <= 95 && b <= 105 && abs(r - g) <= 20 && abs(g - b) <= 25) hits++
                    x += stepX
                }
                if (tot > 0) {
                    val f = hits.toFloat() / tot.toFloat()
                    if (f > best) best = f
                }
                y += 2
            }
            return best
        }

        val topB = maxBorderFrac(y0, y0 + bandH)
        val botB = maxBorderFrac(y1 - bandH, y1)
        if (topB < 0.85f || botB < 0.85f) return false

        val mx0 = x0 + ((x1 - x0) * 0.10f).toInt()
        val mx1 = x1 - ((x1 - x0) * 0.10f).toInt()
        val my0 = y0 + ((y1 - y0) * 0.25f).toInt()
        val my1 = y1 - ((y1 - y0) * 0.25f).toInt()
        var hpFill = 0
        var redTxt = 0
        var total = 0
        var y = my0
        while (y <= my1) {
            var x = mx0
            while (x <= mx1) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                total++
                val isRed = r >= 135 && g <= 65 && b <= 65 && (r - g) >= 75
                val isGreenFill = g >= 65 && (g - r) >= 18 && (g - b) >= 18
                val isDarkEmpty = r <= 55 && g <= 55 && b <= 60
                if (isRed) redTxt++
                if (isGreenFill || isRed || isDarkEmpty) hpFill++
                x += stepX
            }
            y += 2
        }
        if (total < 16) return false
        return (hpFill.toFloat() / total.toFloat()) >= 0.72f && (redTxt.toFloat() / total.toFloat()) >= 0.03f
    }

    /**
     * v130: Lê o nome limpo do alvo travado diretamente da barrinha superior esquerda (ex.: "Pombo", "Porco", "Nobre").
     */
    private fun readTopLeftTargetName(frame: Bitmap): String {
        val w = frame.width
        val h = frame.height
        val rx0 = (w * 0.115f).toInt().coerceIn(0, w - 20)
        val rx1 = (w * 0.202f).toInt().coerceIn(rx0 + 16, w)
        val ry0 = (h * 0.194f).toInt().coerceIn(0, h - 12)
        val ry1 = (h * 0.240f).toInt().coerceIn(ry0 + 10, h)
        val rw = rx1 - rx0
        val rh = ry1 - ry0
        if (rw < 16 || rh < 10) return ""
        return runNameOcrOnRegion(frame, rx0, ry0, rw, rh, scaleFactor = 3)
    }

    private fun runNameOcrOnRegion(frame: Bitmap, rx0: Int, ry0: Int, rw: Int, rh: Int, scaleFactor: Int): String {
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        var padded: Bitmap? = null
        return try {
            val pixels = IntArray(rw * rh)
            frame.getPixels(pixels, 0, rw, rx0, ry0, rw, rh)
            val isDark = BooleanArray(rw * rh)
            for (i in pixels.indices) {
                val p = pixels[i]
                if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) <= 88) isDark[i] = true
            }
            val mask = IntArray(rw * rh) { Color.WHITE }
            var inkPx = 0
            for (yy in 0 until rh) {
                val off = yy * rw
                for (xx in 0 until rw) {
                    val p = pixels[off + xx]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val maxC = maxOf(r, g, b)
                    val luma = (r + g + b) / 3
                    // v130: Captura texto VERDE (89,164,65), VERMELHO (179,74,58) e BRANCO/AMARELO do Kakele!
                    // (Antes luma >= 120 descartava 100% dos nomes verdes e vermelhos como Porco/Pombo!)
                    val isGreenText = g >= 125 && (g - r) >= 35 && (g - b) >= 35
                    val isRedText = r >= 135 && (r - g) >= 55 && (r - b) >= 55
                    val isBrightText = maxC >= 175 && luma >= 120
                    if (isGreenText || isRedText || isBrightText) {
                        var hasOutline = false
                        val y0 = (yy - 2).coerceAtLeast(0)
                        val y1 = (yy + 2).coerceAtMost(rh - 1)
                        val x0 = (xx - 2).coerceAtLeast(0)
                        val x1 = (xx + 2).coerceAtMost(rw - 1)
                        outLoop@ for (ny in y0..y1) {
                            val nOff = ny * rw
                            for (nx in x0..x1) {
                                if (isDark[nOff + nx]) {
                                    hasOutline = true
                                    break@outLoop
                                }
                            }
                        }
                        if (hasOutline) {
                            mask[off + xx] = Color.BLACK
                            inkPx++
                        }
                    }
                }
            }
            if (inkPx < 10) return ""
            crop = Bitmap.createBitmap(mask, rw, rh, Bitmap.Config.ARGB_8888)
            val sw = rw * scaleFactor
            val sh = rh * scaleFactor
            scaled = Bitmap.createScaledBitmap(crop, sw, sh, true)
            val pad = 16
            padded = Bitmap.createBitmap(sw + pad * 2, sh + pad * 2, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(padded)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), null)
            val input = InputImage.fromBitmap(padded, 0)
            val res = Tasks.await(mlKitRecognizer.process(input), 200L, TimeUnit.MILLISECONDS)
            res.text.replace("\n", " ").trim()
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { padded?.recycle() }
            runCatching { scaled?.recycle() }
            runCatching { crop?.recycle() }
        }
    }

    /**
     * v130: Lê o nome da criatura logo acima da barra de HP usando texto verde/vermelho/branco + cache de 1.8s
     * para ignorar Porco/Pombo com precisão sem deixar o Auto Atk lento!
     */
    private fun readCreatureNameAboveBar(frame: Bitmap, barX: Float, barY: Float, tileSize: Float): String {
        val now = System.currentTimeMillis()
        cachedNameChecks.removeAll { it.untilMs <= now }
        val hit = cachedNameChecks.firstOrNull {
            hypot((it.x - barX).toDouble(), (it.y - barY).toDouble()) < tileSize * 0.55
        }
        if (hit != null) return hit.name

        val w = frame.width
        val h = frame.height
        val halfW = (tileSize * 1.45f).toInt().coerceIn(28, 175)
        val topH = (tileSize * 0.62f).toInt().coerceIn(14, 76)
        val rx0 = (barX.toInt() - halfW).coerceIn(0, w - 12)
        val rx1 = (barX.toInt() + halfW).coerceIn(rx0 + 10, w)
        val ry0 = (barY.toInt() - topH).coerceIn(0, h - 10)
        val ry1 = (barY.toInt() + 2).coerceIn(ry0 + 8, h)
        val rw = rx1 - rx0
        val rh = ry1 - ry0
        if (rw < 10 || rh < 8) return ""

        val name = runNameOcrOnRegion(frame, rx0, ry0, rw, rh, scaleFactor = 3)
        cachedNameChecks.add(CachedNameEntry(barX, barY, name, isCreatureNameIgnored(name), now + 1800L))
        return name
    }

    // Waypoints Híbridos v42: Odometria Visual de Tela (coordenadas em tiles) + Âncora do Minimapa Inteiro (12x12)
    private val activeWaypoints = mutableListOf<MinimapWaypoint>()
    private var currentWpIndex = 0
    private var prevWpIndex = -1
    private var nextWpReadyTime = 0L
    private var wpStartedAt = 0L
    private var wpNotFoundCount = 0
    private var wpStuckFrames = 0
    private var lastDpadCoordX = Int.MIN_VALUE
    private var lastDpadCoordY = Int.MIN_VALUE
    private var sameCoordHits = 0
    private var sameTileSince: Long = 0L
    private var wpDetourCount = 0
    private var ocrMissStreak = 0
    private var routeValidated = false
    private var routeVisitedCount = 0
    private var routeCleanLap = true
    val routeNavigator = RouteNavigator()
    private var emaMsPerSqm = 135f
    private var lastStrideHoldMs = 0L
    private var lastStrideCoordX = Int.MIN_VALUE
    private var lastStrideCoordY = Int.MIN_VALUE
    private var lastStrideHorizontal = false
    private var lastStrideTime = 0L
    private var wpStuckTotal = 0   // tentativas seguidas de andar sem a câmera mexer (parede = chegou)
    private var wpInitialized = false
    private val mmFullGrid = 12


    private var prevOdomGrid: IntArray? = null
    private var prevOdomFull12: IntArray? = null
    private var livePosX = 0f
    private var livePosY = 0f
    private var hasLivePos = false
    private var knownStartX = 0f
    private var knownStartY = 0f
    private var hasKnownStartPos = false
    private var lastWpCmdDirX = 0f
    private var lastWpCmdDirY = 0f
    private var lastWpCmdTime = 0L

    // Controle de rota (Vai-e-Volta ou Loop)
    var waypointPingPong = true           // true = vai-e-volta (1→N→N-1→1), false = loop (1→N→1)
    private var wpDirection = 1

    // v104: Escolha manual de Waypoint inicial + sentido (portado da v2.1 do PC)
    private var manualStartWpIndex: Int = -1
    private var manualStartWpDir: Int = 1

    // v109: Auto-verificação do D-Pad (corrige automaticamente se pad D/U andar para L/R ou vice-versa!)
    private var lastSentPadDir: String = ""
    private var lastSentPadX: Int = Int.MIN_VALUE
    private var lastSentPadY: Int = Int.MIN_VALUE
    private var lastSentPadZ: Int = Int.MIN_VALUE
    private var lastSentPadTime: Long = 0L
    private var lastMoveAxisHorizontal: Boolean = false

    // v104: Módulo de Pesca Automática (clica na água -> acompanha o círculo branco do peixe até a barra verde fechar)
    @Volatile
    var isFishingEnabled: Boolean = false
    @Volatile
    var isFishingModalActive: Boolean = false
    var fishingWaterPoint: PointF = PointF(0f, 0f)
    private var lastFishCastTime: Long = 0L
    private var lastFishDragTime: Long = 0L
    private var lastFishTargetX: Float = -1f
    private var lastFishTargetY: Float = -1f
    private var lastFishGridX: Float = -1f
    private var lastFishGridY: Float = -1f
    private var lastFishSeenTime: Long = 0L
    private var lastFishBoxLeft: Int = -1
    private var lastFishBoxTop: Int = -1
    // v110: Modelo de fundo persistente por pixel (4 slots de cor + contagem de acertos)
    private val fishGw = 66
    private val fishGh = 42
    private val fishBgSlots = 4
    private val fishBgR = IntArray(fishGw * fishGh * fishBgSlots)
    private val fishBgG = IntArray(fishGw * fishGh * fishBgSlots)
    private val fishBgB = IntArray(fishGw * fishGh * fishBgSlots)
    private val fishBgHits = IntArray(fishGw * fishGh * fishBgSlots)
    private val fishBgN = IntArray(fishGw * fishGh)
    private var fishModalFrames: Int = 0

    private fun resetFishBgModel() {
        fishBgN.fill(0)
        fishBgHits.fill(0)
        fishModalFrames = 0
    }

    fun setStartWaypoint(index: Int, direction: Int) {
        manualStartWpIndex = index
        manualStartWpDir = if (direction >= 0) 1 else -1
        lastValidCoord = null
        pendingGlitchCoord = null
        lastSentPadDir = ""
        if (activeWaypoints.isNotEmpty() && index in activeWaypoints.indices) {
            wpInitialized = true
            gotoWaypoint(index, manualStartWpDir, System.currentTimeMillis(), fromIdx = index)
        }
    }

    fun clearManualStartWaypoint() {
        manualStartWpIndex = -1
    }

    fun isClosedLoopRoute(): Boolean {
        val n = activeWaypoints.size
        if (n < 3) return false
        val a = activeWaypoints.first()
        val b = activeWaypoints.last()
        return a.wz == b.wz && hypot((a.wx - b.wx).toDouble(), (a.wy - b.wy).toDouble()) <= 8.0
    }
    private var wpBestDistTiles = Float.MAX_VALUE
    private var wpTotalStartedAt = 0L
    private var lastWpFullScanTime = 0L
    private val wpNoProgressTimeoutMs = 7000L
    private val wpHardTimeoutMs = 14000L

    // Auto Atk estilo bot de Tibia
    private var lockLostSince = 0L
    private var lastKillTime = 0L
    private var lastCombatTime = 0L
    private val killConfirmMs = 220L          // v130: troca rápida p/ próximo atacante (antes 700ms travava parado!)
    private val postKillGraceMs = 220L        // v130: resposta rápida após abate
    private val idleSwordIntervalMs = 1500L   // sem rota: espera 1,5s antes de usar a espada (prioriza mob mais perto)
    private val idleSwordIntervalWpMs = 4000L // com rota: espada só de vez em quando

    private val ignoredSpots = mutableListOf<IgnoredSpot>()

    // Coleira para manter a patrulha perto do spot
    private var offsetX = 0f
    private var offsetY = 0f
    private var chaseVecX = 0f
    private var chaseVecY = 0f
    private var lastPatrolVecX = 0f
    private var lastPatrolVecY = 0f
    var leashTiles = 5.5f

    private val patrolDirs = arrayOf(
        Pair(0f, -2.4f),   // 0: Cima
        Pair(-2.4f, 0f),   // 1: Esquerda
        Pair(0f, 2.4f),    // 2: Baixo
        Pair(2.4f, 0f),    // 3: Direita
        Pair(-2.0f, -2.0f),// 4: Cima-Esquerda
        Pair(2.0f, -2.0f), // 5: Cima-Direita
        Pair(-2.0f, 2.0f), // 6: Baixo-Esquerda
        Pair(2.0f, 2.0f)   // 7: Baixo-Direita
    )
    private var patrolDirIdx = 0
    private var lastMovedDirIdx = -1
    private var sameDirSteps = 0
    private var prevFrameSig: IntArray? = null

    private val tapGapMs = 220L
    private val uiButtonTapDurationMs = 95L
    private val mapTapDurationMs = 60L
    private val noPigPatrolDelayMs = 2800L

    fun setButtonTemplate(key: String, template: IntArray) {
        if (template.size == templateGrid * templateGrid) {
            iconTemplates[key] = template
        }
    }

    fun hasButtonTemplate(key: String): Boolean = iconTemplates.containsKey(key)

    private fun getButtonPoint(key: String): PointF = when (key) {
        "hurBtn" -> hurButton
        "atkSBtn" -> atkSButton
        "healSpellBtn" -> healSpellButton
        "hpPotBtn" -> hpPotButton
        "mpPotBtn" -> mpPotButton
        "chaseBtn" -> chaseButton
        "attackBtn" -> attackButton
        else -> PointF(0f, 0f)
    }

    private fun setButtonPoint(key: String, pt: PointF) {
        when (key) {
            "hurBtn" -> hurButton = pt
            "atkSBtn" -> atkSButton = pt
            "healSpellBtn" -> healSpellButton = pt
            "hpPotBtn" -> hpPotButton = pt
            "mpPotBtn" -> mpPotButton = pt
            "chaseBtn" -> chaseButton = pt
            "attackBtn" -> attackButton = pt
        }
    }

    /**
     * Localiza o botão pelo desenho salvo:
     * 1) Checa rápido (<1ms) se o ícone ainda está na posição salva.
     * 2) Se você arrastou para outro canto, varre a tela, acha o desenho e atualiza a posição sozinho.
     */
    private fun resolveButtonPosition(
        frame: Bitmap,
        key: String,
        now: Long,
        defaultXRatio: Float = 0f,
        defaultYRatio: Float = 0f
    ): PointF {
        val current = getButtonPoint(key)
        val template = iconTemplates[key]
        val patchSize = (frame.height * 0.040f).toInt().coerceIn(32, 64)

        if (template != null) {
            // 1) Checagem instantânea na última posição conhecida
            if (current.x > 0f && current.y > 0f) {
                val mad = computeTemplateMad(frame, current.x.toInt(), current.y.toInt(), patchSize, template)
                if (mad < 34f) {
                    return current
                }
            }

            // 2) Não está mais lá: varre a tela (respeitando intervalo anti-lag caso o ícone esteja em cooldown)
            val lastScan = lastTemplateScanTime[key] ?: 0L
            if (now - lastScan >= templateScanCooldownMs) {
                lastTemplateScanTime[key] = now
                val found = findTemplateOnScreen(frame, patchSize, template)
                if (found != null) {
                    setButtonPoint(key, found)
                    onButtonRelocated(key, found.x, found.y)
                    return found
                }
            }
        }

        if (current.x > 0f && current.y > 0f) return current
        if (defaultXRatio > 0f && defaultYRatio > 0f) {
            return PointF(frame.width * defaultXRatio, frame.height * defaultYRatio)
        }
        return PointF(0f, 0f)
    }

    private fun computeTemplateMad(
        frame: Bitmap,
        cx: Int,
        cy: Int,
        patchSize: Int,
        template: IntArray
    ): Float {
        val w = frame.width
        val h = frame.height
        val half = patchSize / 2
        val x0 = cx - half
        val y0 = cy - half
        if (x0 < 0 || y0 < 0 || x0 + patchSize >= w || y0 + patchSize >= h) return 999f

        var totalDiff = 0L
        val step = patchSize.toFloat() / templateGrid.toFloat()
        var idx = 0
        for (gy in 0 until templateGrid) {
            val py = (y0 + (gy + 0.5f) * step).toInt().coerceIn(0, h - 1)
            for (gx in 0 until templateGrid) {
                val px = (x0 + (gx + 0.5f) * step).toInt().coerceIn(0, w - 1)
                val p = frame.getPixel(px, py)
                val t = template[idx++]
                totalDiff += abs(Color.red(p) - Color.red(t)) +
                    abs(Color.green(p) - Color.green(t)) +
                    abs(Color.blue(p) - Color.blue(t))
            }
        }
        return totalDiff.toFloat() / (templateGrid * templateGrid * 3f)
    }

    private fun computeCoarseMad(
        frame: Bitmap,
        cx: Int,
        cy: Int,
        patchSize: Int,
        template: IntArray
    ): Float {
        val w = frame.width
        val h = frame.height
        val half = patchSize / 2
        val x0 = cx - half
        val y0 = cy - half
        if (x0 < 0 || y0 < 0 || x0 + patchSize >= w || y0 + patchSize >= h) return 999f

        val step = patchSize.toFloat() / templateGrid.toFloat()
        var totalDiff = 0L
        var count = 0
        // Amostra 9 pontos-chave (3x3) para descartar rápido o que não combina
        for (gy in intArrayOf(2, 6, 9)) {
            val py = (y0 + (gy + 0.5f) * step).toInt().coerceIn(0, h - 1)
            for (gx in intArrayOf(2, 6, 9)) {
                val px = (x0 + (gx + 0.5f) * step).toInt().coerceIn(0, w - 1)
                val p = frame.getPixel(px, py)
                val t = template[gy * templateGrid + gx]
                totalDiff += abs(Color.red(p) - Color.red(t)) +
                    abs(Color.green(p) - Color.green(t)) +
                    abs(Color.blue(p) - Color.blue(t))
                count++
            }
        }
        return totalDiff.toFloat() / (count * 3f)
    }

    private fun findTemplateOnScreen(
        frame: Bitmap,
        patchSize: Int,
        template: IntArray
    ): PointF? {
        val w = frame.width
        val h = frame.height
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, 0, 0, w, h)

        val margin = patchSize / 2 + 4
        val half = patchSize / 2
        val stepF = patchSize.toFloat() / templateGrid.toFloat()
        val step = 12

        fun coarseFromBuf(cx: Int, cy: Int): Float {
            val x0 = cx - half
            val y0 = cy - half
            var diff = 0L
            for (gy in intArrayOf(2, 6, 9)) {
                val py = (y0 + (gy + 0.5f) * stepF).toInt().coerceIn(0, h - 1)
                val rowOff = py * w
                for (gx in intArrayOf(2, 6, 9)) {
                    val px = (x0 + (gx + 0.5f) * stepF).toInt().coerceIn(0, w - 1)
                    val p = pixels[rowOff + px]
                    val t = template[gy * templateGrid + gx]
                    diff += abs(((p shr 16) and 0xFF) - ((t shr 16) and 0xFF)) +
                        abs(((p shr 8) and 0xFF) - ((t shr 8) and 0xFF)) +
                        abs((p and 0xFF) - (t and 0xFF))
                }
            }
            return diff.toFloat() / 27f
        }

        fun fullFromBuf(cx: Int, cy: Int): Float {
            val x0 = cx - half
            val y0 = cy - half
            var diff = 0L
            var idx = 0
            for (gy in 0 until templateGrid) {
                val py = (y0 + (gy + 0.5f) * stepF).toInt().coerceIn(0, h - 1)
                val rowOff = py * w
                for (gx in 0 until templateGrid) {
                    val px = (x0 + (gx + 0.5f) * stepF).toInt().coerceIn(0, w - 1)
                    val p = pixels[rowOff + px]
                    val t = template[idx++]
                    diff += abs(((p shr 16) and 0xFF) - ((t shr 16) and 0xFF)) +
                        abs(((p shr 8) and 0xFF) - ((t shr 8) and 0xFF)) +
                        abs((p and 0xFF) - (t and 0xFF))
                }
            }
            return diff.toFloat() / (templateGrid * templateGrid * 3f)
        }

        var bestMad = 34f
        var bestX = -1
        var bestY = -1

        var y = margin
        while (y < h - margin) {
            var x = margin
            while (x < w - margin) {
                if (coarseFromBuf(x, y) < 44f) {
                    val full = fullFromBuf(x, y)
                    if (full < bestMad) {
                        bestMad = full
                        bestX = x
                        bestY = y
                    }
                }
                x += step
            }
            y += step
        }

        if (bestX < 0) return null

        var refinedX = bestX
        var refinedY = bestY
        for (dy in -8..8 step 4) {
            for (dx in -8..8 step 4) {
                val nx = (bestX + dx).coerceIn(margin, w - margin - 1)
                val ny = (bestY + dy).coerceIn(margin, h - margin - 1)
                val mad = fullFromBuf(nx, ny)
                if (mad < bestMad) {
                    bestMad = mad
                    refinedX = nx
                    refinedY = ny
                }
            }
        }
        return PointF(refinedX.toFloat(), refinedY.toFloat())
    }

    fun isHealingActive(): Boolean {
        return isHealSpellEnabled || isHpPotEnabled || isMpPotEnabled || isLowHpAlertEnabled
    }

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.HUNTING
        val now = System.currentTimeMillis()
        lastActionTime = now
        lastTapTime = 0L
        lastLockTapTime = 0L
        lastChaseTapTime = 0L
        lastPatrolTapTime = 0L
        hadLockedTarget = false
        confirmedRedBox = false
        lastLockedDist = Float.MAX_VALUE
        bestApproachDist = Float.MAX_VALUE
        lastProgressTime = now
        lastPigAttackTime = now
        returnViaMapStep = 0
        returnViaMapTime = 0L
        meleeSince = 0L
        noPigSince = 0L
        ignoredSpots.clear()
        patrolDirIdx = 0
        lastMovedDirIdx = -1
        sameDirSteps = 0
        prevFrameSig = null
        offsetX = 0f; offsetY = 0f
        chaseVecX = 0f; chaseVecY = 0f
        lastPatrolVecX = 0f; lastPatrolVecY = 0f
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        pausedFlag = false
        currentState = State.IDLE
        hadLockedTarget = false
        confirmedRedBox = false
        returnViaMapStep = 0
        prevFrameSig = null
        ignoredSpots.clear()
        onStatusChanged("Parado")
    }

    fun setPaused(paused: Boolean) {
        pausedFlag = paused
        if (paused) {
            onStatusChanged("Pausado")
        } else if (isRunning || isAutoAtkEnabled || isWaypointsEnabled) {
            val now = System.currentTimeMillis()
            lastProgressTime = now
            lastPigAttackTime = now
            lastAnyProgressTime = now
            returnViaMapStep = 0
            nextWpReadyTime = 0L
            wpStartedAt = now
            wpTotalStartedAt = now
            wpBestDistTiles = Float.MAX_VALUE
            prevOdomGrid = null
        prevOdomFull12 = null
            lockLostSince = 0L
            onStatusChanged("Retomando...")
        }
    }

    fun setAutoHur(enabled: Boolean) {
        isAutoHurEnabled = enabled
        if (enabled) {
            lastHurCastTime = 0L
            emitHurStatus("Ativando...")
        } else {
            emitHurStatus("OFF")
        }
    }

    fun setAutoAtkS(enabled: Boolean) {
        isAutoAtkSEnabled = enabled
        if (enabled) {
            lastAtkSCastTime = 0L
            emitAtkSStatus("Ativando...")
        } else {
            emitAtkSStatus("OFF")
        }
    }

    fun setAutoAtk(enabled: Boolean) {
        isAutoAtkEnabled = enabled
        val now = System.currentTimeMillis()
        hadAnyLockedTarget = false
        lastAnyLockedDist = Float.MAX_VALUE
        bestAnyDist = Float.MAX_VALUE
        lastAnyProgressTime = now
        lastAutoAtkTapTime = 0L
        lastApproachWalkTime = 0L
        noAnyTargetSince = 0L
        lockLostSince = 0L
        lastKillTime = 0L
        lastCombatTime = 0L
        if (enabled) {
            onStatusChanged("Auto Atk ON: buscando alvos...")
        } else if (!isRunning && !isWaypointsEnabled) {
            onStatusChanged("Parado")
        }
    }

    fun setKnownStartPosition(x: Float, y: Float, valid: Boolean) {
        knownStartX = x
        knownStartY = y
        hasKnownStartPos = valid
    }

    fun loadMinimapWaypoints(wps: List<MinimapWaypoint>) {
        activeWaypoints.clear()
        activeWaypoints.addAll(wps)
        routeNavigator.loadRouteBreadcrumbs(
            wps.filter { it.isGlobalCoord }.map { RouteNavigator.GridTile(it.wx.toInt(), it.wy.toInt(), it.wz) }
        )
        currentWpIndex = 0
        prevWpIndex = -1
        nextWpReadyTime = 0L
        wpStartedAt = 0L
        wpNotFoundCount = 0
        wpStuckFrames = 0
        wpInitialized = false
        prevOdomGrid = null
        prevOdomFull12 = null
        hasLivePos = false
        wpDirection = 1
        wpBestDistTiles = Float.MAX_VALUE
        wpTotalStartedAt = 0L
        lastValidCoord = null
        pendingGlitchCoord = null
        lastWpFullScanTime = 0L
    }

    fun setWaypointsEnabled(enabled: Boolean) {
        waypointsEnabledFlag = enabled
        nextWpReadyTime = 0L
        wpStartedAt = System.currentTimeMillis()
        wpNotFoundCount = 0
        wpStuckFrames = 0
        wpInitialized = false
        prevWpIndex = -1
        prevOdomGrid = null
        prevOdomFull12 = null
        hasLivePos = false
        wpDirection = if (manualStartWpIndex >= 0) manualStartWpDir else 1
        wpBestDistTiles = Float.MAX_VALUE
        wpTotalStartedAt = wpStartedAt
        routeValidated = false
        routeVisitedCount = 0
        routeCleanLap = true
        emaMsPerSqm = 105f
        lastStrideHoldMs = 0L
        if (enabled) {
            routeNavigator.resetTelemetry(wpStartedAt)
        }
        lastStrideCoordX = Int.MIN_VALUE
        lastStrideCoordY = Int.MIN_VALUE
        lastStrideTime = 0L
        if (enabled) {
            if (activeWaypoints.isEmpty()) {
                waypointsEnabledFlag = false
                onStatusChanged("Nenhuma posição na Hunt!")
            } else {
                onStatusChanged("Waypoints ON (${activeWaypoints.size} pontos)")
            }
        } else if (!isRunning && !isAutoAtkEnabled) {
            onStatusChanged("Parado")
        }
    }

    fun getMinimapCenter(screenW: Int, screenH: Int): PointF {
        val cx = if (minimapCenter.x > 0f) minimapCenter.x else screenW * 0.9595f
        val cy = if (minimapCenter.y > 0f) minimapCenter.y else screenH * 0.1035f
        return PointF(cx, cy)
    }

    /**
     * Captura a "digital visual" (10x10 pixels com média de bloco) do terreno ao redor do personagem no minimapa.
     * Patch compacto (0.022w x 0.046h) dobra o alcance de busca dentro do quadrado do minimapa.
     */
    /**
     * Captura a assinatura 12x12 (144 pixels) do MINIMAPA INTEIRO (~85% da área útil).
     * Como enxerga corredores, paredes, escadas e salas ao redor, nunca confunde dois pontos diferentes.
     */
    fun extractFullMinimap12(frame: Bitmap): IntArray? {
        val w = frame.width
        val h = frame.height
        val center = getMinimapCenter(w, h)
        val halfW = (w * 0.036f).toInt().coerceIn(22, 110)
        val halfH = (h * 0.075f).toInt().coerceIn(22, 110)
        val x0 = (center.x.toInt() - halfW).coerceAtLeast(0)
        val y0 = (center.y.toInt() - halfH).coerceAtLeast(0)
        val cropW = (halfW * 2).coerceAtMost(w - x0)
        val cropH = (halfH * 2).coerceAtMost(h - y0)
        if (cropW < 16 || cropH < 16) return null

        val crop = Bitmap.createBitmap(frame, x0, y0, cropW, cropH)
        val scaled = Bitmap.createScaledBitmap(crop, mmFullGrid, mmFullGrid, true)
        crop.recycle()
        val out = IntArray(mmFullGrid * mmFullGrid)
        scaled.getPixels(out, 0, mmFullGrid, 0, 0, mmFullGrid, mmFullGrid)
        scaled.recycle()
        return if (isValidMinimapTemplate(out)) out else null
    }

    fun isValidMinimapTemplate(tpl: IntArray): Boolean {
        if (tpl.size != mmFullGrid * mmFullGrid) return false
        var sumLum = 0L
        for (p in tpl) {
            sumLum += (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
        }
        return (sumLum / tpl.size) >= 8L
    }

    /**
     * Compara duas assinaturas 12x12 do minimapa inteiro (ignorando apenas o pontinho 2x2 central do jogador).
     * Retorna Pair(MAD, sNCC). Funciona em neve, caverna escura, pedra, areia e grama.
     */
    fun compareFullMinimap12(live12: IntArray, wp12: IntArray): Pair<Float, Float> {
        val expected = mmFullGrid * mmFullGrid
        if (live12.size != expected || wp12.size != expected) return Pair(999f, -1f)
        var diff = 0L
        var count = 0
        var sumCR = 0L; var sumCG = 0L; var sumCB = 0L
        var sumTR = 0L; var sumTG = 0L; var sumTB = 0L
        val cR = IntArray(expected); val cG = IntArray(expected); val cB = IntArray(expected)
        val tR = IntArray(expected); val tG = IntArray(expected); val tB = IntArray(expected)

        for (gy in 0 until mmFullGrid) {
            for (gx in 0 until mmFullGrid) {
                // Ignora apenas o pontinho central 2x2 onde fica o jogador
                if (gx in 5..6 && gy in 5..6) continue
                val idx = gy * mmFullGrid + gx
                val p = live12[idx]
                val t = wp12[idx]
                val pr = (p shr 16) and 0xFF; val pg = (p shr 8) and 0xFF; val pb = p and 0xFF
                val tr = (t shr 16) and 0xFF; val tg = (t shr 8) and 0xFF; val tb = t and 0xFF
                diff += abs(pr - tr) + abs(pg - tg) + abs(pb - tb)
                cR[count] = pr; cG[count] = pg; cB[count] = pb
                tR[count] = tr; tG[count] = tg; tB[count] = tb
                sumCR += pr; sumCG += pg; sumCB += pb
                sumTR += tr; sumTG += tg; sumTB += tb
                count++
            }
        }
        if (count < 80) return Pair(999f, -1f)
        val mad = diff.toFloat() / (count * 3f)

        val mCR = sumCR.toFloat() / count; val mCG = sumCG.toFloat() / count; val mCB = sumCB.toFloat() / count
        val mTR = sumTR.toFloat() / count; val mTG = sumTG.toFloat() / count; val mTB = sumTB.toFloat() / count
        var num = 0.0
        var denC = 0.0
        var denT = 0.0
        for (i in 0 until count) {
            val dcr = cR[i] - mCR; val dcg = cG[i] - mCG; val dcb = cB[i] - mCB
            val dtr = tR[i] - mTR; val dtg = tG[i] - mTG; val dtb = tB[i] - mTB
            num += (dcr * dtr + dcg * dtg + dcb * dtb).toDouble()
            denC += (dcr * dcr + dcg * dcg + dcb * dcb).toDouble()
            denT += (dtr * dtr + dtg * dtg + dtb * dtb).toDouble()
        }
        val minEnergy = count * 25.0
        if (denC < minEnergy || denT < minEnergy) {
            return Pair(mad, if (mad < 8f) 0.85f else 0f)
        }
        val ncc = (num / kotlin.math.sqrt(denC * denT)).toFloat()
        return Pair(mad, ncc)
    }

    // =========================================================================
    // ODOMETRIA PELO MINIMAPA INTEIRO 36x36 (v52, Full-Overlap)
    // - Acompanha até ±8,9 tiles/s em X e Y (nunca corta velocidade com Hur!)
    // - 100% imune ao HUD aberto, monstros, textos de dano e paredes uniformes
    // - Funciona em qualquer bioma (caverna, neve, deserto, pedra, grama)
    // =========================================================================
    private val mmOdomSz = 36
    private val mmOdomMax = 16
    private val mmOdomPxPerTile = 1.8f

    fun captureOdometryGrid(frame: Bitmap): IntArray? {
        val w = frame.width
        val h = frame.height
        val center = getMinimapCenter(w, h)
        val halfW = (w * 0.036f).toInt().coerceIn(22, 110)
        val halfH = (h * 0.075f).toInt().coerceIn(22, 110)
        val x0 = (center.x.toInt() - halfW).coerceAtLeast(0)
        val y0 = (center.y.toInt() - halfH).coerceAtLeast(0)
        val cropW = (halfW * 2).coerceAtMost(w - x0)
        val cropH = (halfH * 2).coerceAtMost(h - y0)
        if (cropW < 16 || cropH < 16) return null

        val crop = Bitmap.createBitmap(frame, x0, y0, cropW, cropH)
        val scaled = Bitmap.createScaledBitmap(crop, mmOdomSz, mmOdomSz, true)
        crop.recycle()
        val out = IntArray(mmOdomSz * mmOdomSz)
        scaled.getPixels(out, 0, mmOdomSz, 0, 0, mmOdomSz, mmOdomSz)
        scaled.recycle()
        return out
    }

    /**
     * Mede quantos quadrados (dxTiles, dyTiles) o personagem andou entre prevGrid e curGrid
     * deslizando o minimapa inteiro 36x36 (Full-Overlap), ignorando apenas o pontinho 4x4 do jogador.
     */
    fun estimateTileDisplacement(
        prevGrid: IntArray,
        curGrid: IntArray,
        screenW: Int,
        screenH: Int
    ): PointF {
        val sz = mmOdomSz
        if (prevGrid.size != sz * sz || curGrid.size != sz * sz) return PointF(0f, 0f)

        val cMin = sz / 2 - 2
        val cMax = sz / 2 + 1

        fun evalShiftScore(dx: Int, dy: Int, stride: Int): Float {
            val px0 = if (dx < 0) -dx else 0
            val px1 = if (dx > 0) sz - dx else sz
            val py0 = if (dy < 0) -dy else 0
            val py1 = if (dy > 0) sz - dy else sz
            if (px1 - px0 < 12 || py1 - py0 < 12) return 999f

            var diff = 0L
            var cnt = 0
            var py = py0
            while (py < py1) {
                val cy = py + dy
                val pRow = py * sz
                val cRow = cy * sz
                val pInY = py in cMin..cMax
                val cInY = cy in cMin..cMax
                var px = px0
                while (px < px1) {
                    val cx = px + dx
                    if (!((pInY && px in cMin..cMax) || (cInY && cx in cMin..cMax))) {
                        val p = prevGrid[pRow + px]
                        val c = curGrid[cRow + cx]
                        diff += abs(((p shr 16) and 0xFF) - ((c shr 16) and 0xFF)) +
                            abs(((p shr 8) and 0xFF) - ((c shr 8) and 0xFF)) +
                            abs((p and 0xFF) - (c and 0xFF))
                        cnt++
                    }
                    px += stride
                }
                py += stride
            }
            val minCells = if (stride == 2) 40 else 140
            if (cnt < minCells) return 999f
            val mad = diff.toFloat() / (cnt * 3f)
            return mad + 0.12f * hypot(dx.toDouble(), dy.toDouble()).toFloat()
        }

        val m0 = evalShiftScore(0, 0, 1)
        if (m0 < 2.2f) return PointF(0f, 0f)

        var bestSc = 999f
        var bestDx = 0
        var bestDy = 0

        var dy = -mmOdomMax
        while (dy <= mmOdomMax) {
            var dx = -mmOdomMax
            while (dx <= mmOdomMax) {
                val sc = evalShiftScore(dx, dy, 2)
                if (sc < bestSc) {
                    bestSc = sc
                    bestDx = dx
                    bestDy = dy
                }
                dx += 2
            }
            dy += 2
        }

        var refX = bestDx
        var refY = bestDy
        bestSc = 999f
        val yMin = (bestDy - 2).coerceAtLeast(-mmOdomMax)
        val yMax = (bestDy + 2).coerceAtMost(mmOdomMax)
        val xMin = (bestDx - 2).coerceAtLeast(-mmOdomMax)
        val xMax = (bestDx + 2).coerceAtMost(mmOdomMax)
        for (ry in yMin..yMax) {
            for (rx in xMin..xMax) {
                val sc = evalShiftScore(rx, ry, 1)
                if (sc < bestSc) {
                    bestSc = sc
                    refX = rx
                    refY = ry
                }
            }
        }

        val rawMad = bestSc - 0.12f * hypot(refX.toDouble(), refY.toDouble()).toFloat()
        if (m0 <= bestSc + 0.8f || rawMad > 24.0f || (refX == 0 && refY == 0)) return PointF(0f, 0f)

        // Minimapa deslocou para a ESQUERDA (refX < 0) => personagem andou para a DIREITA (+dxTiles)
        val dxTiles = -refX.toFloat() / mmOdomPxPerTile
        val dyTiles = -refY.toFloat() / mmOdomPxPerTile
        return PointF(dxTiles, dyTiles)
    }

    // =========================================================================
    // JANELA "MAPA" DO KAKELE (v53): Detecção Automática + OCR (X, Y, Z)
    // =========================================================================

    private fun buildDigitTemplates(): Array<FloatArray> {
        val tw = 10
        val th = 14
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
            typeface = Typeface.DEFAULT_BOLD
        }
        return Array(10) { d ->
            val bmp = Bitmap.createBitmap(44, 52, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.BLACK)
            canvas.drawText(d.toString(), 4f, 40f, paint)

            var minX = 44; var maxX = -1; var minY = 52; var maxY = -1
            for (y in 0 until 52) {
                for (x in 0 until 44) {
                    if (Color.red(bmp.getPixel(x, y)) > 80) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            val cw = (maxX - minX + 1).coerceAtLeast(1)
            val ch = (maxY - minY + 1).coerceAtLeast(1)
            val cropped = Bitmap.createBitmap(bmp, minX.coerceIn(0, 43), minY.coerceIn(0, 51), cw.coerceAtMost(44 - minX.coerceIn(0, 43)), ch.coerceAtMost(52 - minY.coerceIn(0, 51)))
            bmp.recycle()
            val norm = Bitmap.createScaledBitmap(cropped, tw, th, true)
            cropped.recycle()
            val out = FloatArray(tw * th)
            for (y in 0 until th) {
                for (x in 0 until tw) {
                    out[y * tw + x] = Color.red(norm.getPixel(x, y)) / 255f
                }
            }
            norm.recycle()
            out
        }
    }

    private fun isKakeleFramePixel(p: Int): Boolean {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return r in 34..135 && g in 34..135 && b in 40..150 &&
            abs(r - g) <= 16 && (b - r) in -6..38
    }

    /**
     * Detecta automaticamente a janela "Mapa" aberta do Kakele em qualquer lugar da tela
     * (estacionada à direita, centralizada ou à esquerda). Atualiza a zona de exclusão do Auto Atk.
     */
    /**
     * Retorna a área fixa do "Mapa" no canto superior direito (exatamente onde a moldura guia fica).
     * Proporções medidas direto na tela do Kakele: largura = 0.620h, altura = 0.728h, margem direita = 2.8%.
     */
    fun getFixedMapaCanvas(w: Int, h: Int): MapaRect {
        // Proporção calibrada para a janela Mapa do Kakele (alinha borda verde e caixa X,Y,Z)
        val ww = (h * 0.615f).toInt().coerceIn(120, (w * 0.44f).toInt())
        val wh = (h * 0.735f).toInt().coerceIn(140, (h * 0.90f).toInt())
        val wRight = (w * 0.985f).toInt().coerceAtMost(w - 2)
        val wLeft = (wRight - ww).coerceAtLeast((w * 0.58f).toInt())
        val wTop = (h * 0.025f).toInt().coerceAtLeast(2)
        val wBot = (wTop + wh).coerceAtMost(h - 2)

        val cLeft = (wLeft + (ww * 0.028f).toInt()).coerceIn(0, w - 1)
        val cRight = (wRight - (ww * 0.022f).toInt()).coerceIn(cLeft + 10, w - 1)
        val cTop = (wTop + (wh * 0.068f).toInt()).coerceIn(0, h - 1)
        val cBot = (wBot - (wh * 0.105f).toInt()).coerceIn(cTop + 10, h - 1)
        return MapaRect(cLeft, cTop, cRight, cBot, wLeft, wTop, wRight, wBot)
    }

    /**
     * Localiza primeiro a moldura REAL da janela Mapa. Assim, arrastar a janela
     * não deixa a navegação presa às coordenadas antigas do canto superior direito.
     * A moldura fixa fica apenas como fallback para telas em que a borda não foi detectada.
     */
    /**
     * v101: Verifica se a janela Mapa está aberta dentro da moldura fixa (Guia Verde),
     * independente do bioma (caverna escura, neve, deserto, pedra ou grama), checando
     * a moldura cinza-azulada da janela no topo/base/laterais da Guia.
     */
    private fun isMapaOpenAtFixedGuide(frame: Bitmap, fixed: MapaRect): Boolean {
        val w = frame.width
        val h = frame.height
        val yTop = fixed.winTop.coerceIn(0, h - 1)
        val yBot = fixed.winBottom.coerceIn(0, h - 1)
        val xLeft = fixed.winLeft.coerceIn(0, w - 1)
        val xRight = fixed.winRight.coerceIn(0, w - 1)
        var hits = 0
        var samples = 0
        val stepX = ((xRight - xLeft) / 14).coerceAtLeast(6)
        var x = xLeft
        while (x <= xRight) {
            samples += 2
            var topHit = false
            for (dy in -4..6 step 2) {
                if (isKakeleFramePixel(frame.getPixel(x, (yTop + dy).coerceIn(0, h - 1)))) {
                    topHit = true; break
                }
            }
            if (topHit) hits++
            var botHit = false
            for (dy in -6..4 step 2) {
                if (isKakeleFramePixel(frame.getPixel(x, (yBot + dy).coerceIn(0, h - 1)))) {
                    botHit = true; break
                }
            }
            if (botHit) hits++
            x += stepX
        }
        return samples > 0 && (hits.toFloat() / samples.toFloat()) >= 0.35f
    }

    fun resolveMapaAndCoords(frame: Bitmap, applyTemporalFilter: Boolean = true): Pair<MapaRect, WorldCoord>? {
        val detected = detectMapaCanvas(frame)
        if (detected != null) {
            val detectedCoord = readMapaCoords(frame, detected, applyTemporalFilter)
            if (detectedCoord != null) return Pair(detected, detectedCoord)
            if (lastOcrRawDebug.startsWith("chk:")) return null
        }

        val fixed = getFixedMapaCanvas(frame.width, frame.height)
        if (detected == null && isMapaOpenAtFixedGuide(frame, fixed)) {
            mapaWinLeft = (fixed.winLeft - 6).coerceAtLeast(0).toFloat()
            mapaWinTop = (fixed.winTop - 6).coerceAtLeast(0).toFloat()
            mapaWinRight = (fixed.winRight + 6).coerceAtMost(frame.width).toFloat()
            mapaWinBottom = (fixed.winBottom + 6).coerceAtMost(frame.height).toFloat()
            lastMapaSeenTime = System.currentTimeMillis()
        }
        if (detected != null &&
            abs(detected.cRight - fixed.cRight) <= 18 &&
            abs(detected.cBot - fixed.cBot) <= 18
        ) {
            return null
        }
        val fixedCoord = readMapaCoords(frame, fixed, applyTemporalFilter)
        if (fixedCoord != null) {
            mapaWinLeft = (fixed.winLeft - 6).coerceAtLeast(0).toFloat()
            mapaWinTop = (fixed.winTop - 6).coerceAtLeast(0).toFloat()
            mapaWinRight = (fixed.winRight + 6).coerceAtMost(frame.width).toFloat()
            mapaWinBottom = (fixed.winBottom + 6).coerceAtMost(frame.height).toFloat()
            lastMapaSeenTime = System.currentTimeMillis()
            return Pair(fixed, fixedCoord)
        }
        return null
    }

    fun detectMapaCanvas(frame: Bitmap): MapaRect? {
        val w = frame.width
        val h = frame.height
        if (w < 300 || h < 200) return null

        val step = (h / 180).coerceIn(2, 6)
        val gw = w / step
        val gh = h / step
        if (gw < 40 || gh < 40) return null

        val isFrame = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            val py = (gy * step).coerceIn(0, h - 1)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val px = (gx * step).coerceIn(0, w - 1)
                if (isKakeleFramePixel(frame.getPixel(px, py))) {
                    isFrame[rowOff + gx] = true
                }
            }
        }

        // Dilatação horizontal de 1 célula para não perder bordas finas na subamostragem
        val isFrameV = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val left = if (gx > 0) isFrame[rowOff + gx - 1] else false
                val right = if (gx + 1 < gw) isFrame[rowOff + gx + 1] else false
                isFrameV[rowOff + gx] = isFrame[rowOff + gx] || left || right
            }
        }

        val minH = (gh * 0.46f).toInt()
        val maxH = (gh * 0.88f).toInt()
        val maxGap = (gh * 0.040f).toInt().coerceIn(3, 14)
        val vBarsX = IntArray(gw * 2)
        val vBarsY0 = IntArray(gw * 2)
        val vBarsY1 = IntArray(gw * 2)
        var vCount = 0

        for (gx in 0 until gw) {
            var inRun = false
            var s = 0
            var gap = 0
            for (gy in 0 until gh) {
                if (isFrameV[gy * gw + gx]) {
                    if (!inRun) { inRun = true; s = gy; gap = 0 } else gap = 0
                } else if (inRun) {
                    gap++
                    if (gap > maxGap) {
                        val e = gy - gap
                        val len = e - s
                        if (len in minH..maxH && vCount < vBarsX.size) {
                            vBarsX[vCount] = gx; vBarsY0[vCount] = s; vBarsY1[vCount] = e; vCount++
                        }
                        inRun = false
                    }
                }
            }
            if (inRun) {
                val e = gh - 1 - gap
                val len = e - s
                if (len in minH..maxH && vCount < vBarsX.size) {
                    vBarsX[vCount] = gx; vBarsY0[vCount] = s; vBarsY1[vCount] = e; vCount++
                }
            }
        }

        val minW = (gh * 0.46f).toInt()
        val maxW = (gh * 0.78f).toInt()
        val yTol = (gh * 0.08f).toInt().coerceAtLeast(4)
        var bestSc = 0f
        var bestRect: MapaRect? = null

        for (i in 0 until vCount) {
            val lx = vBarsX[i]; val ly0 = vBarsY0[i]; val ly1 = vBarsY1[i]
            for (j in i + 1 until vCount) {
                val rx = vBarsX[j]; val ry0 = vBarsY0[j]; val ry1 = vBarsY1[j]
                val dx = rx - lx
                if (dx < minW) continue
                if (dx > maxW) break
                if (abs(ly0 - ry0) > yTol || abs(ly1 - ry1) > yTol) continue

                val y0 = (ly0 + ry0) / 2
                val y1 = (ly1 + ry1) / 2
                val dy = y1 - y0
                if (dy <= 10) continue

                // Confirma barras horizontais superior e inferior da moldura
                var topHits = 0
                var botHits = 0
                val topBandEnd = (y0 + (gh * 0.06f).toInt().coerceAtLeast(3)).coerceAtMost(gh - 1)
                val botBandStart = (y1 - (gh * 0.04f).toInt().coerceAtLeast(2)).coerceAtLeast(0)
                val botBandEnd = (y1 + 2).coerceAtMost(gh - 1)
                for (gx in lx..rx) {
                    var th = false
                    for (gy in y0..topBandEnd) {
                        if (isFrame[gy * gw + gx]) { th = true; break }
                    }
                    if (th) topHits++
                    var bh = false
                    for (gy in botBandStart..botBandEnd) {
                        if (isFrame[gy * gw + gx]) { bh = true; break }
                    }
                    if (bh) botHits++
                }
                val topRatio = topHits.toFloat() / (dx + 1)
                val botRatio = botHits.toFloat() / (dx + 1)
                if (topRatio > 0.65f && botRatio > 0.65f) {
                    val sc = topRatio + botRatio
                    if (sc > bestSc) {
                        bestSc = sc
                        val wLeft = (lx * step).coerceIn(0, w - 1)
                        val wRight = (rx * step).coerceIn(wLeft + 10, w - 1)
                        val wTop = (y0 * step).coerceIn(0, h - 1)
                        val wBot = (y1 * step).coerceIn(wTop + 10, h - 1)
                        val ww = wRight - wLeft
                        val wh = wBot - wTop
                        val cLeft = (wLeft + (ww * 0.030f).toInt()).coerceIn(0, w - 1)
                        val cRight = (wRight - (ww * 0.020f).toInt()).coerceIn(cLeft + 10, w - 1)
                        val cTop = (wTop + (wh * 0.065f).toInt()).coerceIn(0, h - 1)
                        val cBot = (wBot - (wh * 0.118f).toInt()).coerceIn(cTop + 10, h - 1)
                        bestRect = MapaRect(cLeft, cTop, cRight, cBot, wLeft, wTop, wRight, wBot)
                    }
                }
            }
        }

        if (bestRect != null) {
            mapaWinLeft = (bestRect.winLeft - 6).coerceAtLeast(0).toFloat()
            mapaWinTop = (bestRect.winTop - 6).coerceAtLeast(0).toFloat()
            mapaWinRight = (bestRect.winRight + 6).coerceAtMost(w).toFloat()
            mapaWinBottom = (bestRect.winBottom + 6).coerceAtMost(h).toFloat()
            lastMapaSeenTime = System.currentTimeMillis()
        }
        return bestRect
    }

    /**
     * Lê a coordenada global exata (X, Y, Z) exibida em branco no canto inferior direito do "Mapa".
     * Usa templates 10x14 da fonte padrão do Android (Kotlin puro, sem bibliotecas externas).
     */
    fun readMapaCoords(frame: Bitmap, rect: MapaRect, applyTemporalFilter: Boolean = true): WorldCoord? {
        val cw = rect.width
        val ch = rect.height
        if (cw < 80 || ch < 80) return null

        // v102: Recorte mais largo no canto inferior direito do Mapa para nunca cortar X,Y,Z (ex.: "315,170,2")
        val rx0 = (rect.cRight - (cw * 0.72f).toInt()).coerceIn(0, frame.width - 12)
        val rx1 = (rect.cRight + 10).coerceIn(rx0 + 10, frame.width)
        val ry0 = (rect.cBot - (ch * 0.22f).toInt()).coerceIn(0, frame.height - 8)
        val ry1 = (rect.cBot + 10).coerceIn(ry0 + 6, frame.height)
        val rw = rx1 - rx0
        val rh = ry1 - ry0
        if (rw < 16 || rh < 6) {
            lastOcrRawDebug = "roi"
            return null
        }

        fun runMlKitOnBitmap(bmp: Bitmap): String {
            return try {
                val input = InputImage.fromBitmap(bmp, 0)
                val result = Tasks.await(mlKitRecognizer.process(input), 900L, TimeUnit.MILLISECONDS)
                result.text.replace("\n", " ").trim()
            } catch (_: Throwable) {
                ""
            }
        }

        var cleanText = ""
        var parsed: WorldCoord? = null

        val pixels = IntArray(rw * rh)
        frame.getPixels(pixels, 0, rw, rx0, ry0, rw, rh)

        fun runSmoothMask(maskPixels: IntArray, smooth: Boolean = true): String {
            var maskBmp: Bitmap? = null
            var maskScaled: Bitmap? = null
            var paddedBmp: Bitmap? = null
            return try {
                maskBmp = Bitmap.createBitmap(maskPixels, rw, rh, Bitmap.Config.ARGB_8888)
                val sw = rw * 4
                val sh = rh * 4
                // v116: smooth=false (pixel nítido) evita borrar dígitos colados como "111,967,0"!
                maskScaled = Bitmap.createScaledBitmap(maskBmp, sw, sh, smooth)
                val pad = 24
                paddedBmp = Bitmap.createBitmap(sw + pad * 2, sh + pad * 2, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(paddedBmp)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(maskScaled, pad.toFloat(), pad.toFloat(), null)
                runMlKitOnBitmap(paddedBmp)
            } finally {
                paddedBmp?.recycle()
                maskScaled?.recycle()
                maskBmp?.recycle()
            }
        }

        // Passada 0 (v125): Núcleo Branco Puro com smooth=true PRIMEIRO (evita "0" pixelado virar "4" ou "5" como 106→146/156!)
        val pureWhiteMask = IntArray(rw * rh)
        for (i in 0 until rw * rh) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val minC = minOf(r, g, b)
            val maxC = maxOf(r, g, b)
            pureWhiteMask[i] = if (minC >= 232 && (maxC - minC) <= 20) Color.BLACK else Color.WHITE
        }
        val raw0 = runSmoothMask(pureWhiteMask, smooth = true)
        if (raw0.isNotEmpty()) {
            cleanText = raw0
            parsed = parseWorldCoordMlKit(raw0)
        }
        if (parsed == null) {
            val raw0Crisp = runSmoothMask(pureWhiteMask, smooth = false)
            if (raw0Crisp.isNotEmpty()) {
                cleanText = raw0Crisp
                parsed = parseWorldCoordMlKit(raw0Crisp)
            }
        }
        // v125: Se saltou > 8 tiles (ou é a 1ª leitura da gravação), confirma com contorno escuro (Passada 1)
        // para que pixels claros da água/areia nunca transformem "106" em "146" ou "156"!
        val prevCheck = lastValidCoord
        val suspiciousJump = parsed != null && (
            prevCheck == null ||
                (prevCheck.z == parsed!!.z && hypot((parsed!!.x - prevCheck.x).toDouble(), (parsed!!.y - prevCheck.y).toDouble()) > 8.0)
            )
        val parsedFromPass0 = parsed
        if (suspiciousJump) {
            parsed = null
        }

        // Passada 1 (v81): Texto branco COM contorno escuro do Kakele ao redor (raio 2px).
        if (parsed == null) {
            val isDark = BooleanArray(rw * rh)
            for (i in 0 until rw * rh) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (maxOf(r, g, b) <= 95) isDark[i] = true
            }
            val outlineMask = IntArray(rw * rh) { Color.WHITE }
            for (y in 0 until rh) {
                val rowOff = y * rw
                for (x in 0 until rw) {
                    val p = pixels[rowOff + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val minC = minOf(r, g, b)
                    val maxC = maxOf(r, g, b)
                    if (minC >= 195 && (maxC - minC) <= 38) {
                        var hasOutline = false
                        val y0 = (y - 2).coerceAtLeast(0)
                        val y1 = (y + 2).coerceAtMost(rh - 1)
                        val x0 = (x - 2).coerceAtLeast(0)
                        val x1 = (x + 2).coerceAtMost(rw - 1)
                        loop@ for (ny in y0..y1) {
                            val nOff = ny * rw
                            for (nx in x0..x1) {
                                if (isDark[nOff + nx]) {
                                    hasOutline = true
                                    break@loop
                                }
                            }
                        }
                        if (hasOutline) outlineMask[rowOff + x] = Color.BLACK
                    }
                }
            }
            val raw1 = runSmoothMask(outlineMask)
            if (raw1.isNotEmpty()) {
                cleanText = raw1
                parsed = parseWorldCoordMlKit(raw1)
            }
        }

        if (suspiciousJump) {
            val p1 = parsed
            val p0 = parsedFromPass0
            if (p1 == null) {
                parsed = p0
            } else if (p0 != null && prevCheck != null && p0.z == prevCheck.z && p1.z == prevCheck.z) {
                val d0 = hypot((p0.x - prevCheck.x).toDouble(), (p0.y - prevCheck.y).toDouble())
                val d1 = hypot((p1.x - prevCheck.x).toDouble(), (p1.y - prevCheck.y).toDouble())
                parsed = if (d1 <= d0) p1 else p0
            }
        }

        // Passada 2: Recorte colorido 4x suave COM margem escura de 24px (evita texto colado na borda)
        if (parsed == null) {
            var crop: Bitmap? = null
            var scaled: Bitmap? = null
            var padded: Bitmap? = null
            try {
                crop = Bitmap.createBitmap(frame, rx0, ry0, rw, rh)
                val sw = rw * 4
                val sh = rh * 4
                scaled = Bitmap.createScaledBitmap(crop, sw, sh, true)
                val pad = 24
                padded = Bitmap.createBitmap(sw + pad * 2, sh + pad * 2, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(padded)
                canvas.drawColor(Color.rgb(24, 24, 24))
                canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), null)
                val raw2 = runMlKitOnBitmap(padded)
                if (raw2.isNotEmpty()) {
                    cleanText = raw2
                    parsed = parseWorldCoordMlKit(raw2)
                }
            } finally {
                padded?.recycle()
                scaled?.recycle()
                crop?.recycle()
            }
        }

        // Passada 3 (fallback): Máscara branco puro suave (minC >= 205, sat <= 32)
        if (parsed == null) {
            val whiteMask = IntArray(rw * rh)
            for (i in 0 until rw * rh) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val minC = minOf(r, g, b)
                val maxC = maxOf(r, g, b)
                whiteMask[i] = if (minC >= 205 && (maxC - minC) <= 32) Color.BLACK else Color.WHITE
            }
            val raw3 = runSmoothMask(whiteMask)
            if (raw3.isNotEmpty()) {
                cleanText = raw3
                parsed = parseWorldCoordMlKit(raw3)
            }
        }

        // Passada 4 (v85): Isola pixels claros que tenham contraste local forte com o contorno preto do Kakele,
        // resolvendo casos em que metade do texto (ex.: "201,16") cai sobre piso branco/cinza e só "4,0" lê.
        if (parsed == null) {
            val adaptiveMask = IntArray(rw * rh) { Color.WHITE }
            val luma = IntArray(rw * rh)
            for (i in 0 until rw * rh) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                luma[i] = (r + g + b) / 3
            }
            for (y in 0 until rh) {
                val rowOff = y * rw
                for (x in 0 until rw) {
                    val c = luma[rowOff + x]
                    if (c < 175) continue
                    var minNeighbor = 255
                    val y0 = (y - 2).coerceAtLeast(0)
                    val y1 = (y + 2).coerceAtMost(rh - 1)
                    val x0 = (x - 2).coerceAtLeast(0)
                    val x1 = (x + 2).coerceAtMost(rw - 1)
                    for (ny in y0..y1) {
                        val nOff = ny * rw
                        for (nx in x0..x1) {
                            val v = luma[nOff + nx]
                            if (v < minNeighbor) minNeighbor = v
                        }
                    }
                    // Pixel do texto é branco e está colado no contorno preto (diferença >= 95)
                    if (minNeighbor <= 115 && (c - minNeighbor) >= 95) {
                        adaptiveMask[rowOff + x] = Color.BLACK
                    }
                }
            }
            val raw4 = runSmoothMask(adaptiveMask)
            if (raw4.isNotEmpty()) {
                cleanText = raw4
                parsed = parseWorldCoordMlKit(raw4)
            }
        }

        // Passada 5 (v101 - Bioma Universal): captura texto claro/acinzentado (minC >= 140)
        // sobre fundo escuro de caverna ou piso claro de neve/deserto usando contraste local suave.
        if (parsed == null) {
            val universalMask = IntArray(rw * rh) { Color.WHITE }
            val luma5 = IntArray(rw * rh)
            for (i in 0 until rw * rh) {
                val p = pixels[i]
                luma5[i] = (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
            }
            for (y in 0 until rh) {
                val rowOff = y * rw
                for (x in 0 until rw) {
                    val p = pixels[rowOff + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val minC = minOf(r, g, b)
                    val maxC = maxOf(r, g, b)
                    if (minC < 140 || (maxC - minC) > 48) continue
                    val c = luma5[rowOff + x]
                    var minN = 255
                    val y0 = (y - 2).coerceAtLeast(0)
                    val y1 = (y + 2).coerceAtMost(rh - 1)
                    val x0 = (x - 2).coerceAtLeast(0)
                    val x1 = (x + 2).coerceAtMost(rw - 1)
                    for (ny in y0..y1) {
                        val nOff = ny * rw
                        for (nx in x0..x1) {
                            val v = luma5[nOff + nx]
                            if (v < minN) minN = v
                        }
                    }
                    if (minN <= 105 && (c - minN) >= 55) {
                        universalMask[rowOff + x] = Color.BLACK
                    }
                }
            }
            val raw5 = runSmoothMask(universalMask)
            if (raw5.isNotEmpty()) {
                cleanText = raw5
                parsed = parseWorldCoordMlKit(raw5)
            }
        }

        lastOcrRawDebug = if (cleanText.isEmpty()) "vazio" else cleanText.take(14)
        if (parsed == null) return null

        val now = System.currentTimeMillis()
        val prev = lastValidCoord

        // v109: Repara dígito perdido/sobrando no OCR inclusive em viradas de dezena/centena
        // (ex.: 110 -> 109 lido como "9", ou 119 -> 120 lido como "0" / "20")!
        fun repairAxisDigit(v: Int, ref: Int, maxStep: Int): Int {
            if (abs(v - ref) <= maxStep) return v
            val rs = ref.toString()
            val vs = v.toString()
            if (vs.length < rs.length) {
                val prefixLen = rs.length - vs.length
                val basePrefix = rs.substring(0, prefixLen).toIntOrNull()
                var bestCand = v
                var bestDiff = Int.MAX_VALUE
                if (basePrefix != null) {
                    for (delta in -1..1) {
                        val pVal = basePrefix + delta
                        if (pVal >= 0) {
                            val cand = (pVal.toString() + vs).toIntOrNull()
                            if (cand != null) {
                                val d = abs(cand - ref)
                                if (d <= maxStep && d < bestDiff) {
                                    bestDiff = d
                                    bestCand = cand
                                }
                            }
                        }
                    }
                }
                if (bestDiff <= maxStep) return bestCand
                // Também testa dígito final perdido (ex.: 109 lido como 10)
                val candTail = (vs + rs.substring(vs.length)).toIntOrNull()
                if (candTail != null && abs(candTail - ref) <= maxStep) return candTail
            } else if (vs.length > rs.length) {
                val cand = vs.substring(vs.length - rs.length).toIntOrNull()
                if (cand != null && abs(cand - ref) <= maxStep) return cand
            } else if (vs.length == rs.length && vs.length >= 3 && abs(v - ref) >= 15) {
                // v125: Repara erro clássico de 1 dígito na dezena (ex.: 106 lido como 146/156, 421 como 442)
                if (vs.substring(0, vs.length - 2) == rs.substring(0, rs.length - 2)) {
                    val tv = vs[vs.length - 2].digitToIntOrNull()
                    val tr = rs[rs.length - 2].digitToIntOrNull()
                    val uv = vs[vs.length - 1].digitToIntOrNull()
                    if (tv != null && tr != null && uv != null && abs(tv - tr) >= 2) {
                        val refTens = ref / 10
                        var bestC = v
                        var bestD = Int.MAX_VALUE
                        for (dt in -1..1) {
                            val cand = (refTens + dt) * 10 + uv
                            if (cand >= 0 && abs(cand - ref) <= 5 && abs(cand - ref) < bestD) {
                                bestD = abs(cand - ref)
                                bestC = cand
                            }
                        }
                        if (bestD <= 5) return bestC
                    }
                }
            }
            return v
        }

        var fixed = parsed!!
        val refForRepair: WorldCoord? = when {
            prev != null && (now - lastValidCoordTime < 30000L) -> prev
            applyTemporalFilter && activeWaypoints.isNotEmpty() -> {
                val wpRef = activeWaypoints[currentWpIndex.coerceIn(0, activeWaypoints.size - 1)]
                if (wpRef.isGlobalCoord) WorldCoord(wpRef.wx.toInt(), wpRef.wy.toInt(), wpRef.wz) else null
            }
            else -> null
        }
        if (refForRepair != null) {
            var fx = fixed.x
            var fy = fixed.y
            var fz = fixed.z
            val stepLim = if (prev != null && now - lastValidCoordTime < 10000L) 10 else 20
            if (fz == refForRepair.z) {
                val origFx = fx
                val origFy = fy
                if (abs(origFy - refForRepair.y) <= 10 || abs(origFx - refForRepair.x) < 15) {
                    fx = repairAxisDigit(origFx, refForRepair.x, stepLim)
                }
                if (abs(origFx - refForRepair.x) <= 10 || abs(origFy - refForRepair.y) < 15) {
                    fy = repairAxisDigit(origFy, refForRepair.y, stepLim)
                }
            } else if (applyTemporalFilter && activeWaypoints.isNotEmpty()) {
                val zExistsInRoute = activeWaypoints.any { it.wz == fz }
                if (!zExistsInRoute && abs(fx - refForRepair.x) <= 3 && abs(fy - refForRepair.y) <= 3) {
                    fz = refForRepair.z
                }
            }
            fixed = WorldCoord(fx, fy, fz)
        }
        parsed = fixed

        // Trava rigorosa contra saltos absurdos durante a gravação (bloqueia 101 -> 10 ou 46!)
        if (!applyTemporalFilter) {
            if (prev != null && now - lastValidCoordTime < 12000L && prev.z == parsed.z) {
                val jump = hypot((parsed.x - prev.x).toDouble(), (parsed.y - prev.y).toDouble())
                if (jump > 10.0) {
                    val pend = pendingGlitchCoord
                    if (pend != null && hypot((parsed.x - pend.x).toDouble(), (parsed.y - pend.y).toDouble()) <= 6.0) {
                        lastValidCoord = parsed
                        lastValidCoordTime = now
                        pendingGlitchCoord = null
                        return parsed
                    }
                    pendingGlitchCoord = parsed
                    lastOcrRawDebug = "abs:${parsed.x},${parsed.y}"
                    return null
                }
            }
            lastValidCoord = parsed
            lastValidCoordTime = now
            pendingGlitchCoord = null
            return parsed
        }

        // Trava anti-lixo global (v107): rejeita leituras absurdas a > 45 tiles da rota inteira
        if (activeWaypoints.isNotEmpty()) {
            var minRouteDist = Double.MAX_VALUE
            for (wp in activeWaypoints) {
                if (wp.isGlobalCoord) {
                    val d = hypot((parsed.x - wp.wx).toDouble(), (parsed.y - wp.wy).toDouble())
                    if (d < minRouteDist) minRouteDist = d
                }
            }
            if (minRouteDist < Double.MAX_VALUE && minRouteDist > 45.0) {
                lastOcrRawDebug = "out:${parsed.x},${parsed.y}"
                return null
            }
        }

        // Filtro anti-glitch rigoroso para D-Pad (v87):
        // 1) Em < 2,5s nunca salta > 6,5 tiles (bloqueia erros de 1 dígito como 212 -> 203)
        // 2) Em < 30s nunca salta > 25 tiles sem confirmação dupla (impede lixo de OCR como (2,7) após pausa!)
        if (prev != null && prev.z == parsed.z) {
            val dt = now - lastValidCoordTime
            val jump = hypot((parsed.x - prev.x).toDouble(), (parsed.y - prev.y).toDouble())
            val sprintBudget = if (lastStrideHoldMs > 300L && (now - lastStrideTime) < 3000L) {
                ((lastStrideHoldMs / 65.0) + 4.0).coerceIn(6.5, 22.0)
            } else {
                6.5
            }
            val isGlitch = (dt < 2500L && jump > sprintBudget) || (dt < 30000L && jump > 25.0)
            if (isGlitch) {
                val pend = pendingGlitchCoord
                // v118: Se saltou > 14 tiles E caiu em cima de um waypoint conhecido da rota (destino de portal azul!),
                // confirma em 2 leituras seguidas sem precisar esperar 5s!
                val isRouteTeleportDest = jump > 14.0 && activeWaypoints.any { w ->
                    w.isGlobalCoord && w.wz == parsed.z &&
                        hypot((parsed.x - w.wx).toDouble(), (parsed.y - w.wy).toDouble()) <= 7.0
                }
                val movedBetweenReads = isRouteTeleportDest || (lastTapTime != pendingGlitchTapTime) || (dt > 5000L)
                val confirmTol = if (isRouteTeleportDest) 4.0 else 2.5
                if (pend != null && movedBetweenReads &&
                    hypot((parsed.x - pend.x).toDouble(), (parsed.y - pend.y).toDouble()) <= confirmTol
                ) {
                    lastValidCoord = parsed
                    lastValidCoordTime = now
                    pendingGlitchCoord = null
                    pendingGlitchTapTime = -1L
                    return parsed
                }
                pendingGlitchCoord = parsed
                pendingGlitchTapTime = lastTapTime
                lastOcrRawDebug = "chk:${parsed.x},${parsed.y}"
                return null
            }
        }

        lastValidCoord = parsed
        lastValidCoordTime = now
        pendingGlitchCoord = null
        return parsed
    }

    internal fun parseWorldCoordMlKit(raw: String): WorldCoord? {
        if (raw.isEmpty()) return null
        // Corrige confusões comuns de OCR em fontes pequenas (O->0, l/I->1) apenas dentro de sequências numéricas
        val normalized = raw
            .replace('O', '0').replace('o', '0')
            .replace('l', '1').replace('I', '1')
        val regex = Regex("""(\d{1,4})\s*[,.;:\s]\s*(\d{1,4})\s*[,.;:\s]\s*(\d{1,2})""")
        val matches = regex.findAll(normalized).toList()
        if (matches.isEmpty()) return null
        // Pega a última ocorrência (mais à direita no rodapé do Mapa)
        val m = matches.last()
        val x = m.groupValues[1].toIntOrNull() ?: return null
        val y = m.groupValues[2].toIntOrNull() ?: return null
        val z = m.groupValues[3].toIntOrNull() ?: return null
        if (x !in 0..9999 || y !in 0..9999 || z !in 0..30) return null
        return WorldCoord(x, y, z)
    }

    private fun parseWorldCoord(raw: String): WorldCoord? {
        val cleaned = raw.trim().trim(',')
        val parts = cleaned.split(",").filter { it.isNotEmpty() }
        if (parts.size != 3) return null
        val x = parts[0].toIntOrNull() ?: return null
        val y = parts[1].toIntOrNull() ?: return null
        val z = parts[2].toIntOrNull() ?: return null
        if (x !in 0..9999 || y !in 0..9999 || z !in 0..30) return null
        return WorldCoord(x, y, z)
    }

    fun getTouchpadTarget(dir: String, screenW: Int, screenH: Int): PointF {
        // v113: Centro exato e blindado do D-Pad do Kakele Mobile (0.165 * W, 0.775 * H).
        // Ignora qualquer valor corrompido salvo anteriormente fora da zona segura (0.148..0.195 * W, 0.72..0.82 * H)
        // para que os toques NUNCA caiam fora do D-Pad na água/grama!
        val rawCx = if (touchpadCenter.x >= screenW * 0.148f && touchpadCenter.x <= screenW * 0.195f) {
            touchpadCenter.x
        } else {
            screenW * 0.165f
        }
        val rawCy = if (touchpadCenter.y >= screenH * 0.720f && touchpadCenter.y <= screenH * 0.820f) {
            touchpadCenter.y
        } else {
            screenH * 0.775f
        }
        val offY = screenH * 0.095f
        val offX = (screenW * 0.044f).coerceAtMost(screenH * 0.100f)
        return when (dir) {
            "U" -> PointF(rawCx, (rawCy - offY).coerceAtLeast(10f))
            "D" -> PointF(rawCx, (rawCy + offY).coerceAtMost(screenH - 10f))
            "L" -> PointF((rawCx - offX).coerceAtLeast(10f), rawCy)
            "R" -> PointF((rawCx + offX).coerceAtMost(screenW - 10f), rawCy)
            else -> PointF(rawCx, rawCy)
        }
    }

    private fun emitHurStatus(text: String) {
        if (text != lastHurUiText) {
            lastHurUiText = text
            onHurStatusChanged(text)
        }
    }

    private fun emitAtkSStatus(text: String) {
        if (text != lastAtkSUiText) {
            lastAtkSUiText = text
            onAtkSStatusChanged(text)
        }
    }

    private fun canTap(now: Long): Boolean = (now - lastTapTime) >= tapGapMs

    private fun tapMap(now: Long, x: Float, y: Float, jitter: Float = 3f) {
        val jx = x + Random.nextFloat() * (jitter * 2) - jitter
        val jy = y + Random.nextFloat() * (jitter * 2) - jitter
        onTap(jx, jy, mapTapDurationMs)
        lastTapTime = now
    }

    private fun tapUiButton(now: Long, x: Float, y: Float) {
        val jx = x + Random.nextFloat() * 4f - 2f
        val jy = y + Random.nextFloat() * 4f - 2f
        onTap(jx, jy, uiButtonTapDurationMs)
        lastTapTime = now
    }

    fun processFrame(frame: Bitmap) {
        if (isPaused) return
        val customSpellHandler = onProcessCustomSpells
        if (!isRunning && !isAutoHurEnabled && !isAutoAtkSEnabled && !isAutoAtkEnabled && !isComboAtkEnabled &&
            !isWaypointsEnabled && !isFishingEnabled && !isHealingActive() && !hasMobSpellEnabled && customSpellHandler == null
        ) return
        val now = System.currentTimeMillis()

        // -1) Prioridade máxima: detectar e clicar no Captcha ("Não Estou Trapaceando")
        if (checkAndDismissCaptcha(frame, now)) return

        // 0) Módulo Healing (leitura real de HP% e Mana%, Poção HP, Magia de Cura, Poção MP e Alarme)
        if (isHealingActive()) {
            if (processHealing(frame, now)) return
        }

        // 0.2) Buffs automáticos (Hur e AtkS) com trava de tempo real para nunca spammar
        if (isAutoHurEnabled) {
            if (checkAndRenewHur(frame, now)) return
        }
        if (isAutoAtkSEnabled) {
            if (checkAndRenewAtkS(frame, now)) return
        }
        if (isComboAtkEnabled) {
            if (checkAndRenewComboAtk(frame, now)) return
        }

        // 0.3) v104: Módulo de Pesca Automática (prioridade sobre movimento quando ativo)
        if (isFishingEnabled) {
            if (handleFishingStep(frame, now)) return
        }

        val tileSize = frame.height * 0.0914f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.50f

        // v100: customSpellHandler roda junto com o combate/rota (sem travar Auto Atk ou Waypoints!)
        var customSpellTried = false
        fun runCustomSpellsIfReady(): Boolean {
            if (customSpellTried || customSpellHandler == null) return false
            customSpellTried = true
            val mobCount = if (hasMobSpellEnabled) {
                countNearbyMonstersByHpBar(frame, charX, charY, tileSize)
            } else {
                -1
            }
            return customSpellHandler(frame, now, mobCount)
        }

        val currSig = captureFrameSignature(frame)
        val cameraMoved = prevFrameSig?.let { hasCameraMoved(it, currSig) } ?: true
        prevFrameSig = currSig

        // Atualiza Odometria RGB continuamente com porta de movimento pelo minimapa (zero saltos parado!)
        if (isWaypointsEnabled && activeWaypoints.isNotEmpty() && activeWaypoints.none { it.isGlobalCoord }) {
            val curOdom = captureOdometryGrid(frame)
            val curMm12 = extractFullMinimap12(frame)
            val prevMm12 = prevOdomFull12
            val mmMoved = if (curMm12 != null && prevMm12 != null) {
                compareFullMinimap12(curMm12, prevMm12).first >= 1.8f
            } else true
            if (curMm12 != null) prevOdomFull12 = curMm12

            if (curOdom != null) {
                val prev = prevOdomGrid
                if (prev != null && hasLivePos && mmMoved) {
                    val disp = estimateTileDisplacement(prev, curOdom, frame.width, frame.height)
                    if ((disp.x != 0f || disp.y != 0f) && abs(disp.x) <= 9.5f && abs(disp.y) <= 9.5f) {
                        livePosX += disp.x
                        livePosY += disp.y
                    } else if (cameraMoved && now - lastWpCmdTime in 180L..1200L && (lastWpCmdDirX != 0f || lastWpCmdDirY != 0f)) {
                        livePosX += lastWpCmdDirX * 0.90f
                        livePosY += lastWpCmdDirY * 0.90f
                        lastWpCmdTime = 0L
                    }
                }
                prevOdomGrid = curOdom
            }
        }

        // Modo Auto Atk (ataca todos os targets próximos) + Magias juntas sem travar
        if (isAutoAtkEnabled && !isRunning) {
            val hadCombat = findAnyLockedTarget(frame, charX, charY, tileSize) != null
            // v102: se houver magia de mobs ativa (ex.: Magia 4 roxa) ou combate ativo, testa antes do Auto Atk
            // para evitar que "Auto Atk: travando alvo!" ocupe canTap(now) e bloqueie a Magia 4 com 2+ mobs!
            if (hadCombat || hasMobSpellEnabled) {
                if (runCustomSpellsIfReady()) return
            }
            processAutoAtkFrame(frame, now, charX, charY, tileSize, cameraMoved)
            // Se ainda não testou magias neste frame, aproveita para renovar buffs/magias
            runCustomSpellsIfReady()
            return
        }

        // Se Waypoints está ligado sozinho (sem Bestiário e sem Auto Atk), executa o percurso + magias juntas
        if (!isRunning) {
            if (isWaypointsEnabled && activeWaypoints.isNotEmpty()) {
                handleWaypointStep(frame, now, cameraMoved)
            }
            runCustomSpellsIfReady()
            return
        }

        // 0.5) Se passou de 30s sem atacar nenhum porco (e Waypoints não está ativo), volta ao chiqueirinho pelo minimapa
        if (!isWaypointsEnabled && handleReturnToPenViaMinimap(frame, now)) return

        ignoredSpots.removeAll { it.untilMs <= now }

        if (lastPatrolTapTime > 0L && now - lastPatrolTapTime in 700L..2200L && !cameraMoved) {
            patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
            sameDirSteps = 0
            lastPatrolTapTime = 0L
            offsetX -= lastPatrolVecX; offsetY -= lastPatrolVecY
            lastPatrolVecX = 0f; lastPatrolVecY = 0f
        }

        val allPigs = findAllPigs(frame, charX, charY, tileSize)
        val lockedPig = allPigs.firstOrNull { it.isLocked }

        // 1) v129: Só ativa Perseguir (Vermelho) quando há alvo selecionado e o bonequinho aparece em Cinza/Azul!
        val chaseStatePig = if (lockedPig != null) detectChaseButtonState(frame) else ChaseState.HIDDEN
        if (lockedPig != null && (chaseStatePig == ChaseState.GRAY || chaseStatePig == ChaseState.BLUE) &&
            now - lastChaseTapTime >= 950L && canTap(now)
        ) {
            tapChaseButton(frame, now)
            onStatusChanged("Ativando Perseguir (Vermelho)...")
            return
        }

        // 2) Se JÁ existe um Porco travado com mira vermelha:
        if (lockedPig != null) {
            noPigSince = 0L
            lastPigAttackTime = now
            hadLockedTarget = true
            confirmedRedBox = true
            lastLockedDist = lockedPig.dist
            currentState = State.HUNTING

            if (lockedPig.dist <= tileSize * 1.55f) {
                if (meleeSince == 0L) meleeSince = now
                lastProgressTime = now
                bestApproachDist = lockedPig.dist

                if (attackButton.x > 0f && attackButton.y > 0f && now - lastTapTime > 1200L) {
                    tapUiButton(now, attackButton.x, attackButton.y)
                }

                if (now - meleeSince > 4000L) {
                    blacklistSpot(lockedPig.x, lockedPig.y, now + 3000L)
                    meleeSince = 0L
                    hadLockedTarget = false
                    confirmedRedBox = false
                    pickAndLockNextPig(frame, allPigs, now, charX, charY, tileSize, exclude = lockedPig)
                } else {
                    onStatusChanged("Atacando Porco...")
                }
                return
            }

            meleeSince = 0L
            if (cameraMoved || lockedPig.dist < bestApproachDist - tileSize * 0.22f) {
                lastProgressTime = now
            }
            if (lockedPig.dist < bestApproachDist) {
                bestApproachDist = lockedPig.dist
            }

            if (now - lastProgressTime > 2400L) {
                blacklistSpot(lockedPig.x, lockedPig.y, now + 4000L)
                hadLockedTarget = false
                confirmedRedBox = false
                lastProgressTime = now
                bestApproachDist = Float.MAX_VALUE
                onStatusChanged("Alvo inacessível, trocando...")
                if (!pickAndLockNextPig(frame, allPigs, now, charX, charY, tileSize, exclude = lockedPig)) {
                    doPatrolStep(frame, now, charX, charY, tileSize)
                }
                return
            }

            onStatusChanged("Perseguindo Porco...")
            return
        }

        // 3) Nenhum Porco travado no frame atual:
        if (now - lastLockTapTime < 300L) {
            return
        }

        var justKilled = false
        if (hadLockedTarget && confirmedRedBox && lastLockedDist <= tileSize * 3.0f) {
            hadLockedTarget = false
            confirmedRedBox = false
            lastLockedDist = Float.MAX_VALUE
            meleeSince = 0L
            registerKill()
            currentKills++
            onKillCountUpdated(currentKills, killGoal)
            onTaskKill("porco")
            justKilled = true

            if (currentKills >= killGoal) {
                stop()
                onGoalReached()
                return
            }
        } else {
            hadLockedTarget = false
            confirmedRedBox = false
            meleeSince = 0L
        }

        // 4) Transição instantânea para o próximo Porco
        val lockedNext = pickAndLockNextPig(
            frame = frame,
            allPigs = allPigs,
            now = now,
            charX = charX,
            charY = charY,
            tileSize = tileSize,
            exclude = null,
            statusPrefix = if (justKilled) "Abate ($currentKills/$killGoal) → " else ""
        )

        if (lockedNext) {
            currentState = State.HUNTING
            return
        }

        // 5) Nenhum Porco disponível na tela: Auto Atk / Waypoints / patrulha
        if (isAutoAtkEnabled) {
            processAutoAtkFrame(frame, now, charX, charY, tileSize, cameraMoved)
            return
        }

        if (isWaypointsEnabled && activeWaypoints.isNotEmpty()) {
            handleWaypointStep(frame, now, cameraMoved)
            return
        }

        if (noPigSince == 0L) noPigSince = now
        if (now - noPigSince >= noPigPatrolDelayMs) {
            if (cameraMoved && now - lastPatrolTapTime < 1300L) return
            doPatrolStep(frame, now, charX, charY, tileSize)
        } else {
            onStatusChanged(
                if (justKilled) "Abate ($currentKills/$killGoal) - Procurando..." else "Procurando Porco..."
            )
        }
    }

    /**
     * Lê a porcentagem real das barras de Vida (vermelha) e Mana (azul) no canto superior esquerdo
     * e executa Poção de Vida, Magia de Cura, Poção de Mana e Alarme de HP Crítico.
     */
    // v138: Só considera o HUD tampando HP/MP se invadir o núcleo da barra (x < 0.205w),
    // evitando bloquear a Poção de Mana quando a barrinha minimizada fica logo ao lado (x ~ 0.24w)!
    internal fun isHudCoveringVitals(w: Int, h: Int): Boolean {
        if (hudRight <= hudLeft || hudBottom <= hudTop) return false
        return hudLeft < w * 0.205f && hudRight > w * 0.130f && hudTop < h * 0.095f && hudBottom > h * 0.018f
    }

    private var lastNoManaToastCheckTime = 0L

    /**
     * v127: Fallback de emergência caso o HUD esteja tampando a barra de Mana e o Kakele exiba
     * "Você não tem mana o suficiente." no rodapé central (só roda OCR quando o banner escuro aparece!).
     */
    private fun hasNoManaToast(bitmap: Bitmap, now: Long): Boolean {
        if (now - lastNoManaToastCheckTime < 1400L) return false
        if (!hasUnreachableToast(bitmap)) return false
        lastNoManaToastCheckTime = now
        val w = bitmap.width
        val h = bitmap.height
        val rx0 = (w * 0.36f).toInt().coerceIn(0, w - 20)
        val rx1 = (w * 0.64f).toInt().coerceIn(rx0 + 16, w)
        val ry0 = (h * 0.885f).toInt().coerceIn(0, h - 12)
        val ry1 = (h * 0.955f).toInt().coerceIn(ry0 + 10, h)
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, rx0, ry0, rx1 - rx0, ry1 - ry0)
            scaled = Bitmap.createScaledBitmap(crop, (rx1 - rx0) * 2, (ry1 - ry0) * 2, true)
            val res = Tasks.await(mlKitRecognizer.process(InputImage.fromBitmap(scaled, 0)), 220L, TimeUnit.MILLISECONDS)
            val txt = normalizeCreatureName(res.text)
            txt.contains("mana") || txt.contains("suficiente")
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { scaled?.recycle() }
            runCatching { crop?.recycle() }
        }
    }

    private fun processHealing(frame: Bitmap, now: Long): Boolean {
        if (isHudCoveringVitals(frame.width, frame.height)) {
            // v127: Mesmo se o usuário arrastou o HUD por cima do HP/MP, ainda bebe Poção MP se o jogo avisar falta de mana!
            if (isMpPotEnabled && (mpPotButton.x > 0f || hasButtonTemplate("mpPotBtn")) &&
                now - lastMpPotTime >= potionCooldownMs && (now - lastTapTime) >= 100L &&
                hasNoManaToast(frame, now)
            ) {
                val pt = resolveButtonPosition(frame, "mpPotBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastMpPotTime = now
                    onStatusChanged("Usando Poção MP (aviso sem mana)!")
                    return true
                }
            }
            if (now - lastHudCoverWarnTime >= 6000L) {
                lastHudCoverWarnTime = now
                onStatusChanged("⚠ Arraste o HUD p/ direita (tampando HP/MP)!")
            }
            return false
        }
        val hpPct = readBarPercent(frame, isHp = true)
        val mpPct = readBarPercent(frame, isHp = false)

        if (hpPct != lastReportedHp || mpPct != lastReportedMp) {
            lastReportedHp = hpPct
            lastReportedMp = mpPct
            onVitalsUpdated(hpPct, mpPct)
        }

        // Alarme sonoro se HP cair abaixo do limite crítico
        if (isLowHpAlertEnabled && hpPct in 1..lowHpAlertThreshold) {
            if (now - lastLowHpAlertTime >= lowHpAlertCooldownMs) {
                lastLowHpAlertTime = now
                onLowHpAlert()
            }
        }

        // 1) Prioridade de emergência: Poção de Vida (acha pela imagem mesmo se mover na tela)
        if (isHpPotEnabled && hpPct in 1..hpPotThreshold && (hpPotButton.x > 0f || hasButtonTemplate("hpPotBtn"))) {
            if (now - lastHpPotTime >= potionCooldownMs && (now - lastTapTime) >= 100L) {
                val pt = resolveButtonPosition(frame, "hpPotBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastHpPotTime = now
                    onStatusChanged("Usando Poção HP ($hpPct%)!")
                    return true
                }
            }
        }

        // 2) Magia de Cura (acha pela imagem mesmo se mover na tela)
        if (isHealSpellEnabled && hpPct in 1..healSpellThreshold && (healSpellButton.x > 0f || hasButtonTemplate("healSpellBtn"))) {
            if (now - lastHealSpellTime >= healSpellCooldownMs && now - lastAnySpellCastTime >= 1600L && canTap(now)) {
                val pt = resolveButtonPosition(frame, "healSpellBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastHealSpellTime = now
                    lastAnySpellCastTime = now
                    onStatusChanged("Usando Magia Cura ($hpPct%)!")
                    return true
                }
            }
        }

        // 3) Poção de Mana (v138: dispara por leitura da barra OU pelo aviso "Você não tem mana o suficiente.")
        val mpNeedsPot = (mpPct in 1..mpPotThreshold) || (mpPct <= 0 && hasNoManaToast(frame, now))
        if (isMpPotEnabled && mpNeedsPot && (mpPotButton.x > 0f || hasButtonTemplate("mpPotBtn"))) {
            if (now - lastMpPotTime >= potionCooldownMs && (now - lastTapTime) >= 100L) {
                val pt = resolveButtonPosition(frame, "mpPotBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastMpPotTime = now
                    val tag = if (mpPct > 0) "$mpPct%" else "sem mana"
                    onStatusChanged("Usando Poção MP ($tag)!")
                    return true
                }
            }
        }

        return false
    }

    /**
     * Mede a porcentagem preenchida da barra de HP (vermelha, topo) ou Mana (azul, logo abaixo)
     * no canto superior esquerdo do Kakele. Retorna -1 se a barra não estiver visível (ex.: tela de menu/mapa).
     */
    internal fun readBarPercent(frame: Bitmap, isHp: Boolean): Int {
        val w = frame.width
        val h = frame.height

        // Faixa horizontal das barras de status no Kakele (canto superior esquerdo)
        val xStart = (w * 0.112f).toInt().coerceIn(0, w - 1)
        val xEnd = (w * 0.264f).toInt().coerceIn(xStart + 10, w - 1)

        // Faixa vertical real na tela do celular: HP em ~1.0%..5.2%, Mana em ~5.6%..10.2%
        val yStart = (h * if (isHp) 0.010f else 0.056f).toInt().coerceIn(0, h - 1)
        val yEnd = (h * if (isHp) 0.052f else 0.102f).toInt().coerceIn(yStart + 2, h - 1)

        var bestRowY = -1
        var bestRowScore = 0
        var bestEmptyRowY = -1
        var bestEmptyCount = 0

        for (y in yStart..yEnd step 2) {
            var filled = 0
            var emptyDark = 0
            var totalSamples = 0
            for (x in xStart..xEnd step 4) {
                val p = frame.getPixel(x, y)
                totalSamples++
                if (isHp && isHpBarFilled(p)) filled++
                else if (!isHp && isMpBarBlue(p)) filled++
                else if (isBarEmptyDark(p)) emptyDark++
            }
            val score = filled * 2 + emptyDark
            if (filled >= 3 && score > bestRowScore) {
                bestRowScore = score
                bestRowY = y
            }
            // v124: Reconhece barra VAZIA/CRÍTICA (0-8% de Mana/HP onde há < 3 pixels azuis/verdes!)
            if (totalSamples >= 10 && emptyDark >= (totalSamples * 0.45f).toInt() && emptyDark > bestEmptyCount) {
                bestEmptyCount = emptyDark
                bestEmptyRowY = y
            }
        }

        if (bestRowY == -1) {
            return if (bestEmptyRowY != -1) 1 else -1
        }

        var barLeft = -1
        var barRight = -1
        var lastFilledX = -1

        for (x in xStart..xEnd step 2) {
            val p = frame.getPixel(x, bestRowY)
            val isFilled = if (isHp) isHpBarFilled(p) else isMpBarBlue(p)
            val isEmpty = isBarEmptyDark(p)
            if (isFilled || isEmpty) {
                if (barLeft == -1) barLeft = x
                barRight = x
                if (isFilled) lastFilledX = x
            }
        }

        val totalWidth = barRight - barLeft
        if (barLeft == -1 || totalWidth < (w * 0.05f).toInt()) return -1
        if (lastFilledX <= barLeft) return 1

        val pct = (((lastFilledX - barLeft).toFloat() / totalWidth.toFloat()) * 100f).toInt()
        return pct.coerceIn(1, 100)
    }

    private fun isHpBarFilled(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // No Kakele a barra de HP cheia é VERDE (fica amarela/vermelha ao baixar)
        val isGreen = g >= 85 && (g - r) >= 14 && (g - b) >= 8
        val isYellow = r >= 165 && g >= 140 && b <= 70
        val isRed = r >= 145 && g <= 75 && b <= 75 && (r - g) >= 75
        return isGreen || isYellow || isRed
    }

    private fun isMpBarBlue(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b >= 130 && r <= 95 && (b - r) >= 60
    }

    private fun isBarEmptyDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 8..65 && g in 8..65 && b in 8..70 && abs(r - g) < 20
    }

    /**
     * Auto Atk estilo bot de Tibia:
     * 1) Criatura na tela SEMPRE tem prioridade sobre andar: trava, persegue e luta até morrer.
     * 2) A morte só é confirmada se o alvo some por ~0,7s (ignora piscadas da detecção e não conta kill falso).
     * 3) Sem criatura na tela: segue a rota de Waypoints (se ligada) ou procura alvo com a espada.
     * 4) Depois da luta a rota é retomada no MESMO waypoint (a luta não conta no timeout do ponto).
     */
    private fun processAutoAtkFrame(
        frame: Bitmap,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float,
        cameraMoved: Boolean
    ) {
        ignoredSpots.removeAll { it.untilMs <= now }

        // v131: Só verifica o bonequinho de Perseguir quando há ALVO REAL confirmado (mira vermelha ou barra superior esquerda)!
        // Antes, sem alvo travado, calçamento cinza e água atrás do (0.916,0.935) disparavam cliques falsos no chão ("Desculpe, não é possível.")!
        val topLeftTargetOn = hasTopLeftTargetHud(frame)
        val lockedTarget = findAnyLockedTarget(frame, charX, charY, tileSize)
        val hasConfirmedTarget = (lockedTarget != null) || topLeftTargetOn
        val chaseState = if (hasConfirmedTarget) detectChaseButtonState(frame) else ChaseState.HIDDEN
        val routeOn = isWaypointsEnabled && activeWaypoints.isNotEmpty()

        // 0.1) v137: Com alvo confirmado, tenta virar o bonequinho para VERMELHO no máximo 2x seguidas.
        // Se continuar AZUL/CINZA (ex.: água/piso ou alvo fantasma), bloqueia por 6s para NUNCA travar em loop!
        if (!hasConfirmedTarget || chaseState == ChaseState.RED) {
            chaseTapAttempts = 0
        }
        if (hasConfirmedTarget && (chaseState == ChaseState.GRAY || chaseState == ChaseState.BLUE) &&
            now >= chaseRetryBlockedUntil &&
            now - lastChaseTapTime >= 750L && (now - lastTapTime) >= 100L
        ) {
            chaseTapAttempts++
            if (chaseTapAttempts > 2) {
                chaseRetryBlockedUntil = now + 6000L
                chaseTapAttempts = 0
            } else {
                tapChaseButton(frame, now)
                val fromTxt = if (chaseState == ChaseState.BLUE) "Azul→Vermelho" else "Cinza→Vermelho"
                onStatusChanged("Auto Atk: Perseguir ($fromTxt)...")
                return
            }
        }

        // ---------------------------------------------------------------- COMBATE
        if (lockedTarget != null) {
            topLeftOnlySince = 0L
            hadAnyLockedTarget = true
            lastAnyLockedDist = lockedTarget.dist
            lockLostSince = 0L
            lastCombatTime = now
            noAnyTargetSince = 0L

            // 0.5) v130: Verifica alvo ignorado (Porco, Pombo) usando a barrinha limpa do canto superior esquerdo + barra do mob!
            if (ignoredCreatureNames.isNotEmpty()) {
                val movedTarget = hypot((lockedTarget.x - lastLockedNameCheckX).toDouble(), (lockedTarget.y - lastLockedNameCheckY).toDouble()) > tileSize * 0.55
                if (movedTarget || (now - lastLockedNameCheckTime) >= 750L) {
                    lastLockedNameCheckTime = now
                    lastLockedNameCheckX = lockedTarget.x
                    lastLockedNameCheckY = lockedTarget.y
                    val hudName = if (topLeftTargetOn) readTopLeftTargetName(frame) else ""
                    val lockedBarY = (lockedTarget.y - tileSize * 0.52f).coerceAtLeast(8f)
                    val lockedName = if (hudName.length >= 3) hudName else readCreatureNameAboveBar(frame, lockedTarget.x, lockedBarY, tileSize)
                    if (isCreatureNameIgnored(lockedName)) {
                        blacklistSpot(lockedTarget.x, lockedTarget.y, now + 6000L)
                        hadAnyLockedTarget = false
                        bestAnyDist = Float.MAX_VALUE
                        val alt = findNearestCreatureByHpBar(frame, charX, charY, tileSize, allowBlocked = false)
                        if (alt != null && canTap(now)) {
                            tapMap(now, alt.x, alt.y, jitter = 3f)
                            lastAutoAtkTapTime = now
                            bestAnyDist = alt.dist
                            onStatusChanged("🚫 Ignorando $lockedName → trocando alvo!")
                        } else if (routeOn) {
                            // Destrava o alvo ignorado clicando no próprio tile antes de seguir a rota
                            if (canTap(now)) {
                                tapMap(now, charX, charY, jitter = 2f)
                                lastAutoAtkTapTime = now
                            }
                            resumeRouteAfterCombat(now)
                            onStatusChanged("🚫 Ignorando $lockedName → seguindo rota")
                        } else if (canTap(now)) {
                            tapMap(now, charX, charY, jitter = 2f)
                            lastAutoAtkTapTime = now
                            onStatusChanged("🚫 Ignorando $lockedName")
                        }
                        return
                    }
                }
            }

            // 1) Se já está colado (melee), fica atacando e atualiza progresso
            if (lockedTarget.dist <= tileSize * 1.65f) {
                lastAnyProgressTime = now
                bestAnyDist = lockedTarget.dist
                onStatusChanged("Auto Atk: atacando alvo!")
                return
            }

            // 1.5) v119: PRIORIDADE TOTAL PARA QUEM ESTÁ MAIS PERTO!
            // Se o alvo travado está longe (> 1.90 tiles) e existe outro mob livre colado ou bem mais próximo,
            // troca imediatamente para o mais perto!
            if (lockedTarget.dist > tileSize * 1.90f && now - lastAutoAtkTapTime >= 450L && canTap(now)) {
                val closer = findNearestCreatureByHpBar(frame, charX, charY, tileSize, allowBlocked = false)
                if (closer != null) {
                    val isDifferentMob = hypot((closer.x - lockedTarget.x).toDouble(), (closer.y - lockedTarget.y).toDouble()) >= tileSize * 0.85
                    val muchCloser = closer.dist <= tileSize * 2.15f || closer.dist < lockedTarget.dist - tileSize * 1.35f
                    if (isDifferentMob && muchCloser) {
                        tapMap(now, closer.x, closer.y, jitter = 3f)
                        lastAutoAtkTapTime = now
                        lastAnyProgressTime = now
                        lastApproachWalkTime = 0L
                        bestAnyDist = closer.dist
                        onStatusChanged("Auto Atk: priorizando alvo mais perto!")
                        return
                    }
                }
            }

            // Só conta progresso se a distância REAL até o alvo diminuiu
            if (lockedTarget.dist < bestAnyDist - tileSize * 0.25f) {
                lastAnyProgressTime = now
                bestAnyDist = lockedTarget.dist
            } else if (bestAnyDist == Float.MAX_VALUE) {
                bestAnyDist = lockedTarget.dist
            }

            val behindFence = hasFenceBetween(frame, charX, charY, lockedTarget.x, lockedTarget.y, tileSize)
            val isVeryFar = lockedTarget.dist > tileSize * 3.4f
            val unreachableBanner = lockedTarget.dist > tileSize * 1.75f && hasUnreachableToast(frame)

            // 3) v129: Se o bonequinho VERMELHO já está ativo, espera 1550ms antes de clicar no chão
            // (clicar no chão cedo demais faz o próprio Kakele cancelar "Seguir alvo"!)
            val walkWaitMs = if (chaseState == ChaseState.RED) 1550L else 850L
            if (!behindFence && !isVeryFar && !unreachableBanner && now - lastAnyProgressTime >= walkWaitMs && now - lastApproachWalkTime >= 1100L && canTap(now)) {
                val walkPt = findAdjacentWalkTile(frame, charX, charY, lockedTarget.x, lockedTarget.y, tileSize)
                if (walkPt != null) {
                    tapMap(now, walkPt.x, walkPt.y, jitter = 3f)
                    lastApproachWalkTime = now
                    onStatusChanged("Auto Atk: andando até o alvo...")
                    return
                }
            }

            // 4) v125: Alvo dentro de casa / atrás de parede / água / "Não é possível chegar lá.":
            //    descarta IMEDIATAMENTE (0.55s com toast ou 1.0s-1.7s), blacklist de 18s e silencia espada por 7s!
            val stuckLimit = when {
                unreachableBanner -> 550L
                behindFence -> 1000L
                isVeryFar -> 1200L
                routeOn -> 1700L
                else -> 2100L
            }
            if ((now - lastAnyProgressTime > stuckLimit || (unreachableBanner && now - lastAutoAtkTapTime > 550L)) && canTap(now)) {
                blacklistSpot(lockedTarget.x, lockedTarget.y, now + 18000L)
                idleSwordBlockedUntil = now + 7000L
                hadAnyLockedTarget = false
                lastAnyProgressTime = now
                bestAnyDist = Float.MAX_VALUE
                val alt = findNearestCreatureByHpBar(frame, charX, charY, tileSize, allowBlocked = false)
                if (alt != null) {
                    tapMap(now, alt.x, alt.y, jitter = 3f)
                    lastAutoAtkTapTime = now
                    bestAnyDist = alt.dist
                    onStatusChanged("Auto Atk: alvo atrás de parede → trocando!")
                } else if (routeOn) {
                    resumeRouteAfterCombat(now)
                    onStatusChanged("Auto Atk: alvo inacessível → seguindo rota")
                } else {
                    lastAutoAtkTapTime = now
                    onStatusChanged("Auto Atk: alvo inacessível ignorado")
                }
                return
            }

            onStatusChanged(if (behindFence) "Auto Atk: contornando cerca..." else "Auto Atk: perseguindo alvo...")
            return
        }

        // 0.9) v130: Se a barrinha de alvo (ou bonequinho vermelho) confirma alvo travado mesmo com a mira oculta
        // atrás de outro sprite, NÃO clica de novo no mesmo bicho (evita desmarcar ataque no Kakele!)
        if (topLeftTargetOn) {
            if (topLeftOnlySince == 0L) topLeftOnlySince = now
            // v137: Se a barra superior esquerda ficou presa por > 4.5s sem NENHUMA mira/mob visível na tela,
            // libera o travamento fantasma para o CaveBot voltar a andar na rota!
            if (now - topLeftOnlySince > 4500L) {
                topLeftOnlySince = 0L
                hadAnyLockedTarget = false
                if (routeOn) {
                    resumeRouteAfterCombat(now)
                    onStatusChanged("Auto Atk: alvo fantasma liberado → seguindo rota")
                    handleWaypointStep(frame, now, cameraMoved)
                    return
                }
            }
            hadAnyLockedTarget = true
            lockLostSince = 0L
            lastCombatTime = now
            if (ignoredCreatureNames.isNotEmpty() && topLeftTargetOn && (now - lastLockedNameCheckTime) >= 750L) {
                lastLockedNameCheckTime = now
                val hudName = readTopLeftTargetName(frame)
                if (isCreatureNameIgnored(hudName)) {
                    hadAnyLockedTarget = false
                    if (canTap(now)) {
                        tapMap(now, charX, charY, jitter = 2f)
                        lastAutoAtkTapTime = now
                    }
                    onStatusChanged("🚫 Ignorando $hudName (HUD)")
                    return
                }
            }
            onStatusChanged("Auto Atk: atacando alvo!")
            return
        }

        // ---------------------------------------------------------------- FIM DE LUTA
        if (hadAnyLockedTarget) {
            if (lockLostSince == 0L) lockLostSince = now
            if (now - lockLostSince < killConfirmMs) return

            val died = lastAnyLockedDist <= tileSize * 3.0f
            hadAnyLockedTarget = false
            lastAnyLockedDist = Float.MAX_VALUE
            bestAnyDist = Float.MAX_VALUE
            lockLostSince = 0L
            lastCombatTime = now
            if (died) {
                lastKillTime = now
                onTaskKill("autoatk")
                onStatusChanged("Auto Atk: alvo abatido ✓")
            }
            if (routeOn) resumeRouteAfterCombat(now)
        }

        if (now - lastAutoAtkTapTime < 220L) return

        // ---------------------------------------------------------------- PROCURA ALVO
        // v128: Se o último clique de Auto Atk gerou "Não é possível chegar lá." (mob dentro de casa que nem travou mira!),
        // coloca esse ponto em blacklist de 18s imediatamente e volta para a rota!
        if (lastAutoAtkClickTime > 0L && (now - lastAutoAtkClickTime) <= 1600L && hasUnreachableToast(frame)) {
            blacklistSpot(lastAutoAtkClickX, lastAutoAtkClickY, now + 18000L)
            idleSwordBlockedUntil = now + 7000L
            lastAutoAtkClickTime = 0L
            if (routeOn) {
                resumeRouteAfterCombat(now)
                onStatusChanged("Auto Atk: alvo inacessível → seguindo rota")
                handleWaypointStep(frame, now, cameraMoved)
                return
            }
        }

        // v128: Coleira de Corredor no Auto Atk!
        // - Com Waypoints ligados, limita a busca a 3.1x2.6 tiles.
        // - Se saiu > 3.2 tiles da rota OU > 1.5 tiles para fora da caixa [minX..maxX, minY..maxY] gravada,
        //   só responde a mobs já colados (<= 1.65 tiles) e devolve o controle pros Waypoints voltarem pra rua!
        var offRouteLeash = false
        if (routeOn) {
            val lc = lastValidCoord
            if (lc != null && (now - lastValidCoordTime) < 15000L) {
                var minRouteD = Float.MAX_VALUE
                var rMinX = Float.MAX_VALUE
                var rMaxX = -Float.MAX_VALUE
                var rMinY = Float.MAX_VALUE
                var rMaxY = -Float.MAX_VALUE
                for (w in activeWaypoints) {
                    if (w.isGlobalCoord && (w.wz == 0 || w.wz == lc.z)) {
                        val d = hypot((w.wx - lc.x).toDouble(), (w.wy - lc.y).toDouble()).toFloat()
                        if (d < minRouteD) minRouteD = d
                        if (d <= 35f) {
                            if (w.wx < rMinX) rMinX = w.wx
                            if (w.wx > rMaxX) rMaxX = w.wx
                            if (w.wy < rMinY) rMinY = w.wy
                            if (w.wy > rMaxY) rMaxY = w.wy
                        }
                    }
                }
                val outsideBox = rMinX < Float.MAX_VALUE && (
                    lc.x < rMinX - 1.5f || lc.x > rMaxX + 1.5f ||
                        lc.y < rMinY - 1.5f || lc.y > rMaxY + 1.5f
                    )
                if ((minRouteD < Float.MAX_VALUE && minRouteD > 3.2f) || outsideBox) {
                    offRouteLeash = true
                }
            }
        }
        val maxSearchTilesX = when {
            offRouteLeash -> 1.7f
            routeOn -> 3.1f
            else -> 4.5f
        }
        val maxSearchTilesY = when {
            offRouteLeash -> 1.6f
            routeOn -> 2.6f
            else -> 3.6f
        }
        // v130: Prioridade #0 para quem já está colado te atacando (<= 1.75 tiles), seguido de alvo na rota!
        val meleeAttacker = findNearestCreatureByHpBar(
            frame, charX, charY, tileSize,
            allowBlocked = false,
            maxTilesX = 1.75f,
            maxTilesY = 1.75f
        )
        val nearby = meleeAttacker ?: findNearestCreatureByHpBar(
            frame, charX, charY, tileSize,
            allowBlocked = !routeOn,
            maxTilesX = maxSearchTilesX,
            maxTilesY = maxSearchTilesY
        )
        if (nearby != null && (meleeAttacker != null || !offRouteLeash || nearby.dist <= tileSize * 1.75f)) {
            if (canTap(now)) {
                tapMap(now, nearby.x, nearby.y, jitter = 3f)
                lastAutoAtkTapTime = now
                lastAutoAtkClickX = nearby.x
                lastAutoAtkClickY = nearby.y
                lastAutoAtkClickTime = now
                lastAnyProgressTime = now
                lastApproachWalkTime = 0L
                bestAnyDist = nearby.dist
                noAnyTargetSince = 0L
                onStatusChanged("Auto Atk: travando alvo!")
            }
            // Tem criatura na tela: nunca sai andando pela rota
            return
        }

        // Logo depois de matar, espera um instante pelo próximo bicho antes de andar
        if (now - lastKillTime < postKillGraceMs) {
            onStatusChanged("Auto Atk: procurando próximo alvo...")
            return
        }

        if (noAnyTargetSince == 0L) noAnyTargetSince = now

        // ---------------------------------------------------------------- SEM CRIATURA: ROTA
        if (routeOn) {
            // Espada só de vez em quando (cobre bicho cuja barra não foi detectada) para não travar o caminhar
            if (!offRouteLeash && ignoredCreatureNames.isEmpty() && now >= idleSwordBlockedUntil && now - lastAutoAtkTapTime >= idleSwordIntervalWpMs && canTap(now)) {
                if (tapAttackTargetButton(frame, now)) {
                    lastAutoAtkTapTime = now
                    return
                }
            }
            handleWaypointStep(frame, now, cameraMoved)
            return
        }

        // ---------------------------------------------------------------- SEM ROTA: espada puxa alvo próximo
        if (ignoredCreatureNames.isEmpty() && now >= idleSwordBlockedUntil && now - lastAutoAtkTapTime >= idleSwordIntervalMs && canTap(now)) {
            if (tapAttackTargetButton(frame, now)) {
                lastAutoAtkTapTime = now
                lastAnyProgressTime = now
                lastApproachWalkTime = 0L
                bestAnyDist = Float.MAX_VALUE
                onStatusChanged("Auto Atk: buscando alvo...")
            }
        }
    }

    /**
     * Encontra um quadrado de chão LIVRE (sem cerca, sem água, sem sombra de árvore)
     * imediatamente ao lado do alvo travado para aproximar o personagem sem destravar.
     */
    private fun findAdjacentWalkTile(
        frame: Bitmap,
        charX: Float,
        charY: Float,
        targetX: Float,
        targetY: Float,
        tileSize: Float
    ): PointF? {
        val w = frame.width
        val h = frame.height
        val dx = charX - targetX
        val dy = charY - targetY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
        val ux = dx / dist
        val uy = dy / dist

        // v101: aprende a cor do piso atual debaixo do personagem (funciona em caverna, neve, deserto, pedra, grama, etc.)
        val floorPalette = sampleCurrentFloorColors(frame, charX, charY, tileSize)
        val angles = floatArrayOf(0f, 0.78f, -0.78f, 1.57f, -1.57f, 2.35f, -2.35f)
        for (ang in angles) {
            val cosA = kotlin.math.cos(ang.toDouble()).toFloat()
            val sinA = kotlin.math.sin(ang.toDouble()).toFloat()
            val rx = ux * cosA - uy * sinA
            val ry = ux * sinA + uy * cosA
            val wx = (targetX + rx * tileSize * 0.98f).coerceIn(w * 0.12f, w * 0.86f)
            val wy = (targetY + ry * tileSize * 0.98f).coerceIn(h * 0.12f, h * 0.82f)
            if (isInsideUiExclusion(wx, wy, w, h)) continue
            val p = frame.getPixel(wx.toInt(), wy.toInt())
            if (isPureVoidBlack(p) || isWater(p) || isWoodenFence(p)) continue
            if (!isUniversalWalkableTile(frame, wx.toInt(), wy.toInt(), floorPalette)) continue
            if (hasFenceBetween(frame, charX, charY, wx, wy, tileSize)) continue
            return PointF(wx, wy)
        }
        return null
    }

    internal fun findAnyLockedTarget(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): AnyTarget? {
        val w = bitmap.width
        val h = bitmap.height
        val startX = (w * 0.12f).toInt()
        val endX = (w * 0.86f).toInt()
        val startY = (h * 0.10f).toInt()
        val endY = (h * 0.82f).toInt()

        // v130: Varredura vertical fina (2..4px) para NUNCA pular a borda de 2-3px da mira vermelha do Kakele!
        var best: AnyTarget? = null
        val stepY = (tileSize * 0.03f).toInt().coerceIn(2, 4)
        val stepX = (tileSize * 0.18f).toInt().coerceIn(8, 22)
        val edgeSpan = (tileSize * 0.34f).toInt().coerceIn(12, 42)
        val edgeStep = (edgeSpan / 5).coerceAtLeast(2)

        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                if (!isInsideUiExclusion(x.toFloat(), y.toFloat(), w, h)) {
                    if (isTargetRed(bitmap.getPixel(x, y))) {
                        var horiz = 0
                        var dx = -edgeSpan
                        while (dx <= edgeSpan) {
                            val px = (x + dx).coerceIn(0, w - 1)
                            if (isTargetRed(bitmap.getPixel(px, y))) horiz++
                            dx += edgeStep
                        }
                        if (horiz >= 6) {
                            val cx = x.toFloat()
                            val cyTop = (y + tileSize * 0.48f).coerceIn(h * 0.08f, h * 0.82f)
                            val cyBot = (y - tileSize * 0.48f).coerceIn(h * 0.08f, h * 0.82f)
                            for (cy in floatArrayOf(cyBot, cyTop)) {
                                val dist = hypot((cx - charX).toDouble(), (cy - charY).toDouble()).toFloat()
                                if (dist >= tileSize * 0.45f && hasTrueRedTargetBox(bitmap, cx.toInt(), cy.toInt(), tileSize)) {
                                    if (best == null || dist < best.dist) {
                                        best = AnyTarget(cx, cy, dist, isLocked = true)
                                    }
                                }
                            }
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }
        return best
    }

    /**
     * Detecta qualquer criatura próxima na tela pela barra de vida / nome verde-vivo,
     * amarelo ou vermelho do Kakele, escalando automaticamente pela resolução (tileSize).
     */
    internal fun findNearestCreatureByHpBar(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float,
        allowBlocked: Boolean = true,
        maxTilesX: Float = 4.5f,
        maxTilesY: Float = 3.6f
    ): AnyTarget? {
        val w = bitmap.width
        val h = bitmap.height
        // v124: Raio adaptativo (mais justo com rota ativa para nunca puxar o personagem para fora da trilha!)
        val radiusX = (tileSize * maxTilesX).toInt()
        val radiusY = (tileSize * maxTilesY).toInt()

        val startX = (charX.toInt() - radiusX).coerceAtLeast((w * 0.08f).toInt())
        val endX = (charX.toInt() + radiusX).coerceAtMost((w * 0.90f).toInt())
        val startY = (charY.toInt() - radiusY).coerceAtLeast((h * 0.10f).toInt())
        val endY = (charY.toInt() + radiusY).coerceAtMost((h * 0.86f).toInt())

        // v131: Detecta TANTO barras vivas (opacas) QUANTO barras translúcidas de HP cheio (ex.: Nobre/Pirata com moldura preta!)
        // — rejeitando 100% a grama clara (78,158,54) que fazia o Auto Atk clicar no chão vazio!
        val stepY = (tileSize * 0.035f).toInt().coerceIn(2, 4)
        val stepX = (tileSize * 0.08f).toInt().coerceIn(4, 10)
        val halfBar = (tileSize * 0.24f).toInt().coerceIn(7, 28)
        val barStep = (halfBar / 4).coerceAtLeast(2)
        val sampleDx = (halfBar / 2).coerceAtLeast(2)
        val barHMin = (tileSize * 0.04f).toInt().coerceAtLeast(1)
        val barHMax = (tileSize * 0.13f).toInt().coerceIn(4, 16)
        val outlineOff = (tileSize * 0.07f).toInt().coerceIn(2, 7)

        fun isTranslucentHpGreen(pixel: Int): Boolean {
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            return g >= 86 && r <= 112 && b <= 105 && (g - r) >= 25 && (g - b) >= 20
        }

        fun isStrictBlackBorder(pixel: Int): Boolean {
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            return r <= 44 && g <= 48 && b <= 44 && (r + g + b) <= 120
        }

        class CandBar(val tx: Float, val ty: Float, val barY: Float, val dist: Float, val behind: Boolean)
        val openCands = mutableListOf<CandBar>()
        val blockedCands = mutableListOf<CandBar>()
        val clusterX = tileSize * 0.72f
        val clusterY = tileSize * 0.60f

        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                if (!isInsideUiExclusion(x.toFloat(), y.toFloat(), w, h)) {
                    val p = bitmap.getPixel(x, y)
                    val vivid = isMonsterHpBarPixel(p)
                    val translucent = !vivid && isTranslucentHpGreen(p)
                    if (vivid || translucent) {
                        var detectedX = -1f
                        var detectedBarY = y.toFloat()

                        if (vivid) {
                            var barHits = 0
                            var firstX = -1
                            var lastX = -1
                            var dx = -halfBar
                            while (dx <= halfBar) {
                                val px = (x + dx).coerceIn(0, w - 1)
                                if (isMonsterHpBarPixel(bitmap.getPixel(px, y))) {
                                    if (firstX < 0) firstX = px
                                    lastX = px
                                    barHits++
                                }
                                dx += barStep
                            }
                            if (barHits >= 3 && firstX >= 0) {
                                val midX = (firstX + lastX) / 2
                                val topDark = isDarkOutline(bitmap.getPixel(midX, (y - outlineOff).coerceAtLeast(0))) ||
                                    isDarkOutline(bitmap.getPixel(midX, (y - 2).coerceAtLeast(0)))
                                val botDark = isDarkOutline(bitmap.getPixel(midX, (y + outlineOff).coerceAtMost(h - 1))) ||
                                    isDarkOutline(bitmap.getPixel(midX, (y + 2).coerceAtMost(h - 1)))
                                if (topDark || botDark) {
                                    detectedX = midX.toFloat()
                                }
                            }
                        } else {
                            // Barra verde translúcida (ex.: Nobre 58,102,66 ou 85,174,82): exige moldura PRETA sólida em cima E embaixo!
                            val c0 = (x - halfBar).coerceIn(0, w - 1)
                            val c1 = (x - sampleDx).coerceIn(0, w - 1)
                            val c2 = x
                            val c3 = (x + sampleDx).coerceIn(0, w - 1)
                            val c4 = (x + halfBar).coerceIn(0, w - 1)
                            val cols = intArrayOf(c0, c1, c2, c3, c4)
                            var hpCols = 0
                            for (cx in cols) {
                                val cp = bitmap.getPixel(cx, y)
                                if (isTranslucentHpGreen(cp) || isMonsterHpBarPixel(cp)) hpCols++
                            }
                            if (hpCols >= 4) {
                                var topY = -1
                                for (d in 1..(barHMax + 1)) {
                                    val py = y - d
                                    if (py < 0) break
                                    val upP = bitmap.getPixel(x, py)
                                    if (isStrictBlackBorder(upP)) {
                                        topY = py
                                        break
                                    }
                                    if (!isTranslucentHpGreen(upP) && !isMonsterHpBarPixel(upP)) break
                                }
                                var botY = -1
                                for (d in 1..(barHMax + 1)) {
                                    val py = y + d
                                    if (py >= h) break
                                    val dnP = bitmap.getPixel(x, py)
                                    if (isStrictBlackBorder(dnP)) {
                                        botY = py
                                        break
                                    }
                                    if (!isTranslucentHpGreen(dnP) && !isMonsterHpBarPixel(dnP)) break
                                }
                                val innerH = if (topY >= 0 && botY >= 0) (botY - topY - 1) else -1
                                if (innerH in barHMin..barHMax) {
                                    var topOk = 0
                                    var botOk = 0
                                    for (cx in cols) {
                                        if (isStrictBlackBorder(bitmap.getPixel(cx, topY)) ||
                                            (topY > 0 && isStrictBlackBorder(bitmap.getPixel(cx, topY - 1)))
                                        ) topOk++
                                        if (isStrictBlackBorder(bitmap.getPixel(cx, botY)) ||
                                            (botY + 1 < h && isStrictBlackBorder(bitmap.getPixel(cx, botY + 1)))
                                        ) botOk++
                                    }
                                    if (topOk >= 4 && botOk >= 4) {
                                        detectedX = x.toFloat()
                                        detectedBarY = (topY + botY) * 0.5f
                                    }
                                }
                            }
                        }

                        if (detectedX > 0f) {
                            val tx = detectedX
                            val ty = (detectedBarY + tileSize * 0.62f).coerceAtMost(h * 0.86f)
                            val dist = hypot((tx - charX).toDouble(), (ty - charY).toDouble()).toFloat()
                            val isPlayerBar = abs(tx - charX) < tileSize * 0.72f &&
                                detectedBarY < (charY - tileSize * 0.20f) && detectedBarY > (charY - tileSize * 1.45f)
                            if (!isPlayerBar && dist >= tileSize * 0.55f && !isSpotBlacklisted(tx, ty, tileSize)) {
                                val behind = hasFenceBetween(bitmap, charX, charY, tx, ty, tileSize)
                                val list = if (!behind) openCands else blockedCands
                                val dup = list.any { abs(it.tx - tx) < clusterX && abs(it.ty - ty) < clusterY }
                                if (!dup) {
                                    list.add(CandBar(tx, ty, detectedBarY, dist, behind))
                                }
                            }
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }

        openCands.sortBy { it.dist }
        blockedCands.sortBy { it.dist }

        val checkNames = ignoredCreatureNames.isNotEmpty()
        val nowMs = System.currentTimeMillis()
        var ocrChecked = 0
        fun pickFirstValid(cands: List<CandBar>): AnyTarget? {
            for (c in cands) {
                if (checkNames && ocrChecked < 4) {
                    ocrChecked++
                    val name = readCreatureNameAboveBar(bitmap, c.tx, c.barY, tileSize)
                    if (isCreatureNameIgnored(name)) {
                        blacklistSpot(c.tx, c.ty, nowMs + 3500L)
                        continue
                    }
                }
                return AnyTarget(c.tx, c.ty, c.dist, isLocked = false)
            }
            return null
        }

        val chosenOpen = pickFirstValid(openCands)
        return if (allowBlocked) chosenOpen ?: pickFirstValid(blockedCands) else chosenOpen
    }

    internal fun isMonsterHpBarPixel(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // v122: Inclui verde real do Kakele ~(41,198,66) (b<=80) e vermelho de vida baixa (r>=180),
        // mantendo rejeição total de girassóis (187,139,45), grama, madeira e botões do HUD!
        val brightHpGreen = g >= 158 && r <= 68 && b <= 80 && (g - r) >= 105 && (g - b) >= 100
        val brightHpYellow = r >= 210 && g >= 190 && b <= 48 && (r - b) >= 165 && abs(r - g) <= 45
        val brightHpOrange = r >= 215 && g in 85..160 && b <= 42 && (r - b) >= 175 && (r - g) >= 55
        val brightHpRed = r >= 180 && g <= 48 && b <= 48 && (r - g) >= 140 && (r - b) >= 140
        return brightHpGreen || brightHpYellow || brightHpOrange || brightHpRed
    }

    private fun isDarkBarFrame(bitmap: Bitmap, x: Int, y: Int, w: Int, h: Int): Boolean {
        val px = x.coerceIn(0, w - 1)
        val py = y.coerceIn(0, h - 1)
        val p = bitmap.getPixel(px, py)
        val r = Color.red(p)
        val g = Color.green(p)
        val b = Color.blue(p)
        return r < 72 && g < 85 && b < 72 && (r + g + b) < 195
    }

    /**
     * v122: Conta SOMENTE mobs COLADOS ao redor do personagem (alcance corpo-a-corpo da magia em área):
     * - Converte a posição da barra de HP para o centro do corpo do mob (y + 0.72 * tile)
     * - Só conta se |mobDx| <= 1.55 tiles E |mobDy| <= 1.55 tiles (os 8 SQMs colados no boneco!)
     * - Varredura vertical fina (stepY 1..3px) para nunca pular barras finas quando os mobs já estão colados!
     */
    internal fun isKakeleOptionsModalOpen(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (w * 0.42f).toInt()
        val x1 = (w * 0.58f).toInt()
        val y0 = (h * 0.34f).toInt()
        val y1 = (h * 0.54f).toInt()
        val sx = (w / 140).coerceAtLeast(4)
        val sy = (h / 120).coerceAtLeast(3)
        var modalBlue = 0
        var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (b >= 175 && g in 85..155 && r <= 55 && (b - r) >= 130) modalBlue++
                total++
                x += sx
            }
            y += sy
        }
        return total > 20 && modalBlue >= (total * 0.24f).toInt()
    }

    private fun hpBarColorKind(pixel: Int): Int {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // 1 = Verde / Amarelo / Laranja vivo | 2 = Vermelho (<=30% HP) | 3 = Verde translúcido (exige borda preta em cima E embaixo!)
        if (g >= 158 && r <= 68 && b <= 80 && (g - r) >= 105 && (g - b) >= 100) return 1
        if (r >= 205 && g >= 185 && b <= 52 && (r - b) >= 155 && abs(r - g) <= 45) return 1
        if (r >= 210 && g in 80..165 && b <= 45 && (r - b) >= 165 && (r - g) >= 50) return 1
        if (r >= 180 && g <= 48 && b <= 48 && (r - g) >= 135 && (r - b) >= 135) return 2
        if (g >= 88 && r <= 112 && b <= 105 && (g - r) >= 26 && (g - b) >= 20) return 3
        return 0
    }

    private fun isEmptyHpTrackPixel(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r <= 68 && g <= 68 && b <= 72 && abs(r - g) <= 20 && abs(g - b) <= 20
    }

    private fun isLooseRedPixel(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r >= 155 && g <= 62 && b <= 62 && (r - g) >= 100
    }

    /**
     * v127: Conta apenas mobs COLADOS (<= 1.48 tiles) com proteção total contra falsos disparos em 1 ou 0 mobs:
     * - Centro da barra (midX) obrigatoriamente sólido (sem buracos ocos)
     * - Barras vermelhas (<=30% HP) passam por verificação anti-mira-vermelha, anti-sangue e anti-bandeira:
     *   rejeita bordas verticais da mira, manchas 2D de sangue e exige trilha escura vazia da barra de HP à direita!
     * - Não conta duas vezes um mesmo mob (descarta hit vermelho logo abaixo de uma barra já contada).
     */
    fun countNearbyMonstersByHpBar(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): Int {
        val w = bitmap.width
        val h = bitmap.height
        // Nunca dispara magia de mobs enquanto o menu "Opções" do Kakele estiver aberto!
        if (isKakeleOptionsModalOpen(bitmap)) return 0

        // Caixa justa em volta do personagem (cobre os 8 SQMs colados ao boneco)
        val startX = (charX - tileSize * 2.15f).toInt().coerceAtLeast((w * 0.08f).toInt())
        val endX = (charX + tileSize * 2.15f).toInt().coerceAtMost((w * 0.90f).toInt())
        val startY = (charY - tileSize * 2.65f).toInt().coerceAtLeast((h * 0.10f).toInt())
        val endY = (charY + tileSize * 1.45f).toInt().coerceAtMost((h * 0.78f).toInt())

        val stepY = (tileSize * 0.03f).toInt().coerceIn(1, 3)
        val stepX = (tileSize * 0.06f).toInt().coerceIn(2, 6)
        val halfBar = (tileSize * 0.24f).toInt().coerceIn(7, 28)
        val barStep = (halfBar / 4).coerceAtLeast(2)
        val maxBarH = (tileSize * 0.14f).toInt().coerceIn(4, 18)
        val minSpanRed = (tileSize * 0.18f).toInt().coerceAtLeast(6)
        val minSpanNormal = (tileSize * 0.22f).toInt().coerceAtLeast(7)
        val fullBarW = (tileSize * 0.62f).toInt().coerceAtLeast(14)

        class DetectedBar(val x: Float, val y: Float, val isRed: Boolean)
        val centers = mutableListOf<DetectedBar>()
        val minClusterX = tileSize * 0.70f
        val minClusterY = tileSize * 0.55f

        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                val fx = x.toFloat()
                val fy = y.toFloat()
                if (!isInsideUiExclusion(fx, fy, w, h) &&
                    !isInsideUiExclusion((x - halfBar).toFloat(), fy, w, h) &&
                    !isInsideUiExclusion((x + halfBar).toFloat(), fy, w, h)
                ) {
                    val k0 = hpBarColorKind(bitmap.getPixel(x, y))
                    if (k0 != 0) {
                        var barHits = 0
                        var redHits = 0
                        var firstX = -1
                        var lastX = -1
                        var dx = -halfBar
                        while (dx <= halfBar) {
                            val px = (x + dx).coerceIn(0, w - 1)
                            val kp = hpBarColorKind(bitmap.getPixel(px, y))
                            if (kp != 0) {
                                if (firstX < 0) firstX = px
                                lastX = px
                                barHits++
                                if (kp == 2) redHits++
                            }
                            dx += barStep
                        }
                        val span = if (firstX >= 0) (lastX - firstX) else 0
                        val expectedSamples = if (span > 0) (span / barStep) + 1 else 999
                        val isContiguousBar = barHits >= 3 && span >= minSpanRed && (barHits * 4 >= expectedSamples * 3)
                        if (isContiguousBar) {
                            val midX = (firstX + lastX) / 2
                            // Centro da barra obrigatoriamente sólido (rejeita frestas/ruídos ocos)
                            if (hpBarColorKind(bitmap.getPixel(midX, y)) != 0) {
                                var upEnd = -1
                                for (d in 1..maxBarH) {
                                    val py = y - d
                                    if (py < 0) break
                                    if (hpBarColorKind(bitmap.getPixel(midX, py)) == 0) {
                                        upEnd = py
                                        break
                                    }
                                }
                                var dnEnd = -1
                                for (d in 1..maxBarH) {
                                    val py = y + d
                                    if (py >= h) break
                                    if (hpBarColorKind(bitmap.getPixel(midX, py)) == 0) {
                                        dnEnd = py
                                        break
                                    }
                                }
                                val barH = if (upEnd >= 0 && dnEnd >= 0) (dnEnd - upEnd - 1) else 999
                                if (barH in 1..maxBarH && span.toFloat() >= barH.toFloat() * 1.4f) {
                                    var topDarkCols = 0
                                    var botDarkCols = 0
                                    val cols = intArrayOf(firstX, midX, lastX)
                                    for (cx in cols) {
                                        if (isDarkBarFrame(bitmap, cx, upEnd, w, h) ||
                                            isDarkBarFrame(bitmap, cx, upEnd - 1, w, h)
                                        ) topDarkCols++
                                        if (isDarkBarFrame(bitmap, cx, dnEnd, w, h) ||
                                            isDarkBarFrame(bitmap, cx, dnEnd + 1, w, h)
                                        ) botDarkCols++
                                    }
                                    val hasRealFrame = (topDarkCols >= 2 && botDarkCols >= 1) ||
                                        (botDarkCols >= 2 && topDarkCols >= 1)
                                    if (hasRealFrame) {
                                        val isRedBar = (redHits * 2 >= barHits)
                                        var validBar = true
                                        var barCenterX = midX.toFloat()

                                        if (isRedBar) {
                                            // 1) Rejeita borda horizontal da MIRA VERMELHA (tem linhas vermelhas verticais descendo/subindo nas pontas!)
                                            var vertRedDn = 0
                                            var vertRedUp = 0
                                            val vdStart = (tileSize * 0.14f).toInt().coerceAtLeast(3)
                                            val vdEnd = (tileSize * 0.52f).toInt().coerceAtLeast(7)
                                            val vdStep = (tileSize * 0.09f).toInt().coerceAtLeast(2)
                                            var vd = vdStart
                                            while (vd <= vdEnd) {
                                                if (y + vd < h && (isLooseRedPixel(bitmap.getPixel(firstX, y + vd)) || isLooseRedPixel(bitmap.getPixel(lastX, y + vd)))) {
                                                    vertRedDn++
                                                }
                                                if (y - vd >= 0 && (isLooseRedPixel(bitmap.getPixel(firstX, y - vd)) || isLooseRedPixel(bitmap.getPixel(lastX, y - vd)))) {
                                                    vertRedUp++
                                                }
                                                vd += vdStep
                                            }
                                            if (vertRedDn >= 2 || vertRedUp >= 2) validBar = false

                                            // 2) Rejeita manchas 2D de sangue / bandeira vermelha de parede
                                            if (validBar) {
                                                val offChk = (tileSize * 0.12f).toInt().coerceAtLeast(2)
                                                if ((upEnd - offChk >= 0 && isLooseRedPixel(bitmap.getPixel(midX, upEnd - offChk))) ||
                                                    (dnEnd + offChk < h && isLooseRedPixel(bitmap.getPixel(midX, dnEnd + offChk)))
                                                ) {
                                                    validBar = false
                                                }
                                            }

                                            // 3) Barra vermelha real (<=30% HP) SEMPRE tem a trilha escura vazia da barra logo à direita + borda escura em cima E embaixo!
                                            if (validBar) {
                                                val tStart = lastX + (tileSize * 0.06f).toInt().coerceAtLeast(2)
                                                val tEnd = (firstX + fullBarW).coerceAtMost(w - 2)
                                                val tStep = (tileSize * 0.08f).toInt().coerceAtLeast(2)
                                                if (topDarkCols < 2 || botDarkCols < 2 || (tEnd - tStart) < (tileSize * 0.14f).toInt().coerceAtLeast(4)) {
                                                    validBar = false
                                                } else {
                                                    var tOk = 0
                                                    var tTot = 0
                                                    var txScan = tStart
                                                    while (txScan < tEnd) {
                                                        tTot++
                                                        if (isEmptyHpTrackPixel(bitmap.getPixel(txScan, y))) tOk++
                                                        txScan += tStep
                                                    }
                                                    if (tTot < 2 || tOk * 3 < tTot * 2) validBar = false
                                                }
                                            }
                                            barCenterX = (firstX + fullBarW * 0.5f).coerceAtMost((w - 2).toFloat())
                                        } else {
                                            if (span < minSpanNormal) validBar = false
                                            // v131: Se a barra for verde translúcida (k0 == 3), exige borda PRETA forte em cima E embaixo nas 3 colunas!
                                            if (validBar && k0 == 3) {
                                                if (topDarkCols < 3 || botDarkCols < 3) {
                                                    validBar = false
                                                } else {
                                                    val pTop = bitmap.getPixel(midX, upEnd.coerceIn(0, h - 1))
                                                    val pBot = bitmap.getPixel(midX, dnEnd.coerceIn(0, h - 1))
                                                    val sumTop = Color.red(pTop) + Color.green(pTop) + Color.blue(pTop)
                                                    val sumBot = Color.red(pBot) + Color.green(pBot) + Color.blue(pBot)
                                                    if (sumTop > 125 || sumBot > 125) validBar = false
                                                }
                                            }
                                        }

                                        if (validBar) {
                                            val tx = barCenterX
                                            val ty = y.toFloat()
                                            val isPlayerBar = abs(tx - charX) < tileSize * 0.65f &&
                                                y < (charY - tileSize * 0.28f) && y > (charY - tileSize * 1.38f)
                                            val mobDxTiles = abs(tx - charX) / tileSize
                                            val mobDyTiles = abs((ty + tileSize * 0.72f) - charY) / tileSize
                                            val isMeleeAdjacent = mobDxTiles <= 1.48f && mobDyTiles <= 1.48f
                                            var alreadyCounted = centers.any {
                                                abs(it.x - tx) < minClusterX && abs(it.y - ty) < minClusterY
                                            }
                                            // Nunca conta um hit vermelho logo abaixo de uma barra normal do mesmo mob!
                                            if (!alreadyCounted && isRedBar) {
                                                alreadyCounted = centers.any {
                                                    !it.isRed && abs(it.x - tx) < tileSize * 0.65f && (ty - it.y) > 0f && (ty - it.y) < tileSize * 1.55f
                                                }
                                            }
                                            if (!isPlayerBar && isMeleeAdjacent && !alreadyCounted) {
                                                centers.add(DetectedBar(tx, ty, isRedBar))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }
        // Se o usuário ignorou criaturas (ex.: Porco, Pombo), não conta elas para disparar Enfurecer Peq.!
        if (ignoredCreatureNames.isNotEmpty() && centers.size >= 2) {
            var validCount = 0
            for (c in centers) {
                val nm = readCreatureNameAboveBar(bitmap, c.x, c.y, tileSize)
                if (!isCreatureNameIgnored(nm)) validCount++
            }
            return validCount
        }
        return centers.size
    }

    private fun isDarkOutline(pixel: Int): Boolean {
        return Color.red(pixel) < 55 && Color.green(pixel) < 55 && Color.blue(pixel) < 55
    }

    private fun tapAttackTargetButton(frame: Bitmap, now: Long): Boolean {
        // Espada azul do lado direito (padrão 0.818w, 0.637h medido direto do Kakele)
        val pt = resolveButtonPosition(frame, "attackBtn", now, 0.818f, 0.637f)
        // v134: Se a janela "Mapa" estiver aberta cobrindo a espada azul, NUNCA clica ali
        // (antes clicava na água/parede dentro do Mapa e disparava "Não é possível chegar lá."!)
        if (isPointCoveredByOpenMapa(pt.x, pt.y, now)) return false
        tapUiButton(now, pt.x, pt.y)
        return true
    }

    /**
     * Índice do próximo waypoint (loop ou vai-e-volta). Devolve (novoIndice, novaDirecao).
     */
    private fun stepIndex(idx: Int, dir: Int): Pair<Int, Int> {
        val n = activeWaypoints.size
        if (n <= 1) return Pair(0, 1)
        val step = if (dir >= 0) 1 else -1
        // v104: Se a rota forma volta completa (início e fim <= 8 tiles no mesmo Z) ou modo Loop, continua no mesmo sentido sem inverter!
        if (!waypointPingPong || isClosedLoopRoute()) {
            val nxt = ((idx + step) % n + n) % n
            return Pair(nxt, step)
        }
        var d = step
        var nxt = idx + d
        if (nxt < 0 || nxt >= n) {
            d = -d
            nxt = idx + d
        }
        return Pair(nxt, d)
    }

    private fun gotoWaypoint(newIdx: Int, newDir: Int, now: Long, fromIdx: Int = currentWpIndex) {
        if (fromIdx != newIdx) prevWpIndex = fromIdx
        currentWpIndex = newIdx
        wpDirection = newDir
        wpStartedAt = now
        wpTotalStartedAt = now
        wpNotFoundCount = 0
        wpStuckFrames = 0
        wpStuckTotal = 0
        wpBestDistTiles = Float.MAX_VALUE
        sameCoordHits = 0
        sameTileSince = now
        wpDetourCount = 0
        lastDpadCoordX = Int.MIN_VALUE
        lastDpadCoordY = Int.MIN_VALUE
        ocrMissStreak = 0
    }

    private fun advanceWaypoint(now: Long) {
        val n = activeWaypoints.size
        if (n == 0) return
        val s = stepIndex(currentWpIndex % n, wpDirection)
        gotoWaypoint(s.first, s.second, now)
    }

    /** Chamado quando uma luta termina: zera relógios do waypoint para não expirar por causa da luta. */
    private fun resumeRouteAfterCombat(now: Long) {
        wpStartedAt = now
        wpTotalStartedAt = now
        wpStuckFrames = 0
        wpStuckTotal = 0
        wpNotFoundCount = 0
        wpBestDistTiles = Float.MAX_VALUE
        nextWpReadyTime = now + 320L
    }

    /**
     * Procura qual waypoint melhor combina com o MINIMAPA INTEIRO atual (12x12).
     * Retorna Triple(wpIndex, mad, ncc) ou null se nenhum combinar com confiança.
     */
    private fun matchFullMinimapBest(
        live12: IntArray,
        candidateIndices: Iterable<Int>,
        maxMad: Float = 24f,
        minNcc: Float = 0.45f
    ): Triple<Int, Float, Float>? {
        var bestIdx = -1
        var bestScore = Float.MAX_VALUE
        var bestMad = 999f
        var bestNcc = -1f
        for (i in candidateIndices) {
            if (i !in activeWaypoints.indices) continue
            val (mad, ncc) = compareFullMinimap12(live12, activeWaypoints[i].tpl)
            if (mad <= maxMad && ncc >= minNcc) {
                val score = mad + (1f - ncc) * 14f
                if (score < bestScore) {
                    bestScore = score
                    bestIdx = i
                    bestMad = mad
                    bestNcc = ncc
                }
            }
        }
        return if (bestIdx >= 0) Triple(bestIdx, bestMad, bestNcc) else null
    }

    /**
     * Igual a matchFullMinimapBest, mas devolve null quando outro ponto da rota, LONGE do melhor
     * (> 3 unidades), tem pontuação quase igual (corredor repetido => minimapa não consegue dizer onde estamos).
     */
    private fun matchFullMinimapUnique(
        live12: IntArray,
        maxMad: Float,
        minNcc: Float
    ): Triple<Int, Float, Float>? {
        val best = matchFullMinimapBest(live12, activeWaypoints.indices, maxMad, minNcc) ?: return null
        val bScore = best.second + (1f - best.third) * 14f
        val bw = activeWaypoints[best.first]
        for (i in activeWaypoints.indices) {
            if (i == best.first) continue
            val ow = activeWaypoints[i]
            val sep = hypot((ow.wx - bw.wx).toDouble(), (ow.wy - bw.wy).toDouble())
            if (sep < 3.0) continue
            val (mad, ncc) = compareFullMinimap12(live12, ow.tpl)
            if (mad <= maxMad && ncc >= minNcc) {
                val sc = mad + (1f - ncc) * 14f
                if (sc - bScore < 2.5f) return null
            }
        }
        return best
    }

    /**
     * Verifica se o waypoint targetIdx tem assinatura de minimapa 12x12 ÚNICA em relação
     * a qualquer outro ponto da rota distante (> 3 tiles). Se for única, permite zerar
     * qualquer drift de odometria mesmo que a distância estimada esteja > 3,5 tiles!
     */
    private fun isUniqueMinimapMatch(
        live12: IntArray,
        targetIdx: Int,
        targetMad: Float,
        targetNcc: Float,
        minGap: Float = 2.5f
    ): Boolean {
        val tw = activeWaypoints[targetIdx]
        val tScore = targetMad + (1f - targetNcc) * 14f
        for (i in activeWaypoints.indices) {
            if (i == targetIdx) continue
            val ow = activeWaypoints[i]
            val sep = hypot((ow.wx - tw.wx).toDouble(), (ow.wy - tw.wy).toDouble())
            if (sep < 3.0) continue
            val (mad, ncc) = compareFullMinimap12(live12, ow.tpl)
            val oScore = mad + (1f - ncc) * 14f
            if (oScore - tScore < minGap) return false
        }
        return true
    }

    /**
     * Navegação Híbrida v48 (Odometria de Tela + Âncoras do Minimapa Inteiro 12x12):
     * - Funciona em 100% dos biomas, cavernas, neve, areia, corredores idênticos e grama lisa.
     * - Nunca confunde corredores parecidos (usa o minimapa inteiro 12x12 como âncora).
     * - Nunca trava com "Fora da rota" quando o ponto está a vários quadrados de distância.
     */
    /**
     * Navegação v53 por Coordenadas Globais (X, Y, Z) + Clique Direto na janela "Mapa":
     * - Lê a coordenada real (X, Y, Z) no canto inferior direito do Mapa (zero drift!)
     * - Calcula dx = wpX - curX, dy = wpY - curY e clica direto no destino dentro do Mapa
     * - O pathfinding nativo do Kakele faz curvas em "L", "T", paredes, cercas e árvores em qualquer bioma!
     */
    /**
     * Localiza o pontinho branco exato do personagem no centro do canvas da janela "Mapa".
     * Isso garante 0 px de erro mesmo se a janela Mapa ficar ligeiramente deslocada da moldura guia,
     * evitando clicar na parede acima/abaixo de corredores estreitos ("Não é possível chegar lá.").
     */
    private fun findPlayerDotInMapa(frame: Bitmap, rect: MapaRect): PointF {
        val cx = rect.centerX.toInt()
        val cy = rect.centerY.toInt()
        val radX = (rect.width * 0.16f).toInt().coerceIn(10, 80)
        val radY = (rect.height * 0.16f).toInt().coerceIn(10, 80)
        val x0 = (cx - radX).coerceAtLeast(rect.cLeft + 2)
        val x1 = (cx + radX).coerceAtMost(rect.cRight - 2)
        val y0 = (cy - radY).coerceAtLeast(rect.cTop + 2)
        val y1 = (cy + radY).coerceAtMost(rect.cBot - 2)

        var sumX = 0L
        var sumY = 0L
        var cnt = 0
        for (y in y0..y1) {
            for (x in x0..x1) {
                val p = frame.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r >= 215 && g >= 215 && b >= 215 && abs(r - g) <= 20 && abs(g - b) <= 20) {
                    sumX += x
                    sumY += y
                    cnt++
                }
            }
        }
        // O marcador do jogador é um pequeno agrupamento branco (3..90 pixels)
        if (cnt in 3..140) {
            return PointF(sumX.toFloat() / cnt, sumY.toFloat() / cnt)
        }
        return PointF(rect.centerX, rect.centerY)
    }

    /**
     * v118: Detecta visualmente um portal azul brilhante adjacente ao personagem (U, D, L ou R).
     * Usa o núcleo azul-marinho escuro exclusivo do redemoinho do portal (R<=34, G<=68, B>=65, B>G+20, B>R+35),
     * que dá 0 hits na água do oceano, madeira, grama ou neve!
     */
    private fun detectNearbyBluePortalDir(frame: Bitmap): String? {
        val w = frame.width
        val h = frame.height
        if (w < 300 || h < 200) return null
        val ts = h * 0.0914f
        val cx = w * 0.50f
        val cy = h * 0.50f
        val step = (h / 180).coerceAtLeast(2)

        fun countZone(x0t: Float, x1t: Float, y0t: Float, y1t: Float): Int {
            val x0 = (cx + x0t * ts).toInt().coerceIn(0, w - 1)
            val x1 = (cx + x1t * ts).toInt().coerceIn(x0 + 1, w)
            val y0 = (cy + y0t * ts).toInt().coerceIn(0, h - 1)
            val y1 = (cy + y1t * ts).toInt().coerceIn(y0 + 1, h)
            var hits = 0
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = frame.getPixel(x, y)
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    if (r <= 34 && g <= 68 && b >= 65 && b > g + 20 && b > r + 35) {
                        hits++
                    }
                    x += step
                }
                y += step
            }
            return hits
        }

        val sU = countZone(-0.60f, 0.60f, -2.35f, -0.95f)
        val sD = countZone(-0.60f, 0.60f,  0.55f,  2.05f)
        val sL = countZone(-2.15f, -0.65f, -0.60f, 0.75f)
        val sR = countZone( 0.65f,  2.15f, -0.60f, 0.75f)

        var bestDir: String? = null
        var bestScore = 41 // precisa >= 42 hits (portal real dá ~100-120, água/madeira/grama dá 0!)
        if (sU > bestScore) { bestScore = sU; bestDir = "U" }
        if (sD > bestScore) { bestScore = sD; bestDir = "D" }
        if (sL > bestScore) { bestScore = sL; bestDir = "L" }
        if (sR > bestScore) { bestScore = sR; bestDir = "R" }
        return bestDir
    }

    private fun handleBigMapWaypointStep(frame: Bitmap, now: Long) {
        val n = activeWaypoints.size
        if (n == 0) return

        val resolved = resolveMapaAndCoords(frame, applyTemporalFilter = true)
        if (resolved == null) {
            ocrMissStreak++
            val prev = lastValidCoord
            // Se já estava andando e o OCR falhou 2x seguidas num piso claro/difícil:
            // se já estava a <= 1.5 SQM do waypoint, avança para o próximo WP (evita loop L <-> R);
            // caso contrário, dá 1 passo curto (60ms) para deslocar o fundo do Mapa sem pular 3 SQMs.
            val mapVisible = (now - lastMapaSeenTime) < 12000L
            if (!mapVisible) {
                onStatusChanged("Abra o Mapa na Guia!")
                nextWpReadyTime = now + 450L
                return
            }
            // v116: Também destrava quando trava 2 frames em "chk:" (dá 1 passo limpo em direção ao WP para trocar os dígitos!)
            if (wpInitialized && ocrMissStreak in 2..8 && prev != null) {
                val idx = currentWpIndex % n
                val wp = activeWaypoints[idx]
                val dx = wp.wx - prev.x.toFloat()
                val dy = wp.wy - prev.y.toFloat()
                val prevDist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

                val isEndpoint = (!isClosedLoopRoute()) && (idx == 0 || idx == n - 1)
                if (!isEndpoint && prevDist <= 1.0f && n > 2) {
                    advanceWaypoint(now)
                    ocrMissStreak = 0
                    nextWpReadyTime = now + 120L
                    onStatusChanged("WP ${idx + 1}/$n (piso OCR) → WP ${currentWpIndex + 1}")
                    return
                }

                val dir = if (abs(dx) >= abs(dy)) {
                    if (dx >= 0f) "R" else "L"
                } else {
                    if (dy >= 0f) "D" else "U"
                }
                val pt = getTouchpadTarget(dir, frame.width, frame.height)
                onTap(pt.x, pt.y, 78L)
                lastTapTime = now
                ocrMissStreak = 0
                nextWpReadyTime = now + 220L
                onStatusChanged("WP ${idx + 1}/$n destravando OCR ($dir)")
                return
            }
            val msg = "Lendo coord... (OCR:${lastOcrRawDebug.take(8)})"
            onStatusChanged(msg)
            nextWpReadyTime = now + 340L
            return
        }
        ocrMissStreak = 0
        val rect = resolved.first
        val cur = resolved.second

        // v113: Auto-ajuste destrutivo do D-Pad removido (ele deslocava o centro para fora do D-Pad em passos com lag!).

        // v112: Auto-calibragem de velocidade para personagens rápidos (lvl 500+ / Hur):
        // mede também passadas curtas (>= 80ms) e permite emaMsPerSqm descer até 48ms/SQM para nunca pular 2 tiles num passo de 1 SQM!
        // v133: Registra cada SQM realmente pisado como chão seguro e calibra velocidade (Hur ON vs OFF)!
        routeNavigator.markWalkable(cur.x, cur.y, cur.z)
        val hurCurrentlyActive = isAutoHurEnabled && lastHurCastTime > 0L && (now - lastHurCastTime) < hurDurationMs
        if (lastStrideHoldMs >= 75L && (now - lastStrideTime) < 3000L && lastStrideCoordX != Int.MIN_VALUE) {
            val moved = if (lastStrideHorizontal) abs(cur.x - lastStrideCoordX) else abs(cur.y - lastStrideCoordY)
            val drift = if (lastStrideHorizontal) abs(cur.y - lastStrideCoordY) else abs(cur.x - lastStrideCoordX)
            if (moved in 1..16 && drift == 0) {
                val sample = (lastStrideHoldMs.toFloat() / moved.toFloat()).coerceIn(45f, 260f)
                emaMsPerSqm = emaMsPerSqm * 0.65f + sample * 0.35f
                routeNavigator.recordStrideSample(lastStrideHoldMs, moved, hurCurrentlyActive)
            }
            lastStrideHoldMs = 0L
        }

        fun dirTag(): String = if (wpDirection >= 0) "▶" else "◀"

        // 1) Inicialização (v107): respeita o Waypoint inicial escolhido manualmente (#1 ▶ ou Fim ◀)!
        if (!wpInitialized) {
            wpInitialized = true
            if (manualStartWpIndex in activeWaypoints.indices) {
                gotoWaypoint(manualStartWpIndex, manualStartWpDir, now, fromIdx = manualStartWpIndex)
                onStatusChanged("Início manual → WP ${currentWpIndex + 1}/$n (${dirTag()})")
            } else {
                var nearIdx = 0
                var nearDist = Float.MAX_VALUE
                for (i in activeWaypoints.indices) {
                    val wp = activeWaypoints[i]
                    val floorPenalty = if (wp.wz != cur.z) 500f else 0f
                    val d = hypot((wp.wx - cur.x).toDouble(), (wp.wy - cur.y).toDouble()).toFloat() + floorPenalty
                    if (d < nearDist) {
                        nearDist = d
                        nearIdx = i
                    }
                }
                val initDir = if (isClosedLoopRoute()) {
                    1
                } else if (waypointPingPong && n > 1 && nearIdx == n - 1) {
                    -1
                } else {
                    1
                }
                if (nearDist <= 0.5f && n > 1) {
                    val s = stepIndex(nearIdx, initDir)
                    gotoWaypoint(s.first, s.second, now, fromIdx = nearIdx)
                } else {
                    gotoWaypoint(nearIdx, initDir, now, fromIdx = nearIdx)
                }
                onStatusChanged("Mapa (${cur.x},${cur.y}) → WP ${currentWpIndex + 1}/$n (${dirTag()})")
            }
        }

        var idx = currentWpIndex % n
        if (wpStartedAt == 0L) wpStartedAt = now
        if (wpTotalStartedAt == 0L) wpTotalStartedAt = now

        var wp = activeWaypoints[idx]
        var dx = wp.wx - cur.x.toFloat()
        var dy = wp.wy - cur.y.toFloat()
        var dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        // Helper (v90): verifica se um waypoint é um ponto reto intermediário (mesmo eixo e mesmo sentido
        // entre o anterior e o próximo). Esquinas (90°), retornos/cantos (180°) e pontas retornam FALSE
        // e NUNCA podem ser pulados!
        fun isStraightThrough(wIdx: Int): Boolean {
            if (n < 3 || wIdx <= 0 || wIdx >= n - 1) return false
            val pStep = stepIndex(wIdx, -wpDirection)
            val nStep = stepIndex(wIdx, wpDirection)
            if (pStep.first == wIdx || nStep.first == wIdx || nStep.second != wpDirection) return false
            val pW = activeWaypoints[pStep.first]
            val cW = activeWaypoints[wIdx]
            val nW = activeWaypoints[nStep.first]
            if (pW.wz != cW.wz || nW.wz != cW.wz) return false
            val inDx = cW.wx - pW.wx
            val inDy = cW.wy - pW.wy
            val outDx = nW.wx - cW.wx
            val outDy = nW.wy - cW.wy
            val straightH = abs(inDy) <= 0.5f && abs(outDy) <= 0.5f && (inDx * outDx) > 0.5f
            val straightV = abs(inDx) <= 0.5f && abs(outDx) <= 0.5f && (inDy * outDy) > 0.5f
            return straightH || straightV
        }

        // 2a) Anti-vai-e-volta (v90): só pula waypoints retos intermediários (NUNCA pula cantos/retornos 180° ou esquinas 90°!)
        if (n > 1 && (wp.wz == 0 || wp.wz == cur.z)) {
            var skipped = 0
            while (skipped < 45) {
                val cIdx = currentWpIndex % n
                if (!isStraightThrough(cIdx)) break
                val cWp = activeWaypoints[cIdx]
                val nextStep = stepIndex(cIdx, wpDirection)
                val nIdx = nextStep.first
                if (nIdx == cIdx || nextStep.second != wpDirection) break
                val nWp = activeWaypoints[nIdx]
                if (nWp.wz != cWp.wz) break
                val segDx = nWp.wx - cWp.wx
                val segDy = nWp.wy - cWp.wy
                val sameH = abs(segDy) <= 0.5f && abs(cur.y - cWp.wy) <= 0.5f && abs(segDx) >= 1f
                val sameV = abs(segDx) <= 0.5f && abs(cur.x - cWp.wx) <= 0.5f && abs(segDy) >= 1f
                val passedH = sameH &&
                    ((segDx > 0f && cur.x >= cWp.wx) || (segDx < 0f && cur.x <= cWp.wx)) &&
                    (abs(cur.x - nWp.wx) < abs(cur.x - cWp.wx))
                val passedV = sameV &&
                    ((segDy > 0f && cur.y >= cWp.wy) || (segDy < 0f && cur.y <= cWp.wy)) &&
                    (abs(cur.y - nWp.wy) < abs(cur.y - cWp.wy))
                if (passedH || passedV) {
                    gotoWaypoint(nIdx, nextStep.second, now, fromIdx = cIdx)
                    if (!routeValidated) routeVisitedCount++
                    skipped++
                } else {
                    break
                }
            }
            // 2b) v138: Avanço Inteligente Pós-Combate por Projeção Vetorial (Dot Product)!
            // Se o personagem já ULTRAPASSOU o WP atual no sentido do próximo WP (mesmo que o WP atual
            // ainda esteja a 1-2 SQMs atrás dele), avança direto sem NUNCA voltar para trás!
            if (n > 2) {
                var guardSkip = 0
                while (guardSkip++ < 8) {
                    val cIdx = currentWpIndex % n
                    val cWp = activeWaypoints[cIdx]
                    val nxt = stepIndex(cIdx, wpDirection)
                    if (nxt.first == cIdx || nxt.second != wpDirection) break
                    val nWp = activeWaypoints[nxt.first]
                    if (nWp.wz != cWp.wz || cWp.wz != cur.z) break
                    val segDx = nWp.wx - cWp.wx
                    val segDy = nWp.wy - cWp.wy
                    val segLenSq = segDx * segDx + segDy * segDy
                    if (segLenSq < 0.5f) break
                    // Projeção t em [0..1+]: t > 0 significa que o boneco já passou de cWp em direção a nWp!
                    val dot = (cur.x - cWp.wx) * segDx + (cur.y - cWp.wy) * segDy
                    val t = dot / segLenSq
                    val dToNext = hypot((nWp.wx - cur.x).toDouble(), (nWp.wy - cur.y).toDouble()).toFloat()
                    val dToCur = hypot((cWp.wx - cur.x).toDouble(), (cWp.wy - cur.y).toDouble()).toFloat()
                    // Distância perpendicular do boneco até a linha do segmento cWp -> nWp
                    val segLen = kotlin.math.sqrt(segLenSq.toDouble()).toFloat()
                    val perpDist = abs((cur.x - cWp.wx) * segDy - (cur.y - cWp.wy) * segDx) / segLen
                    val alreadyPassed = (t >= 0.05f && perpDist <= 4.5f && dToNext <= segLen + 3.0f) ||
                        (dToNext <= 6.0f && dToNext < dToCur - 0.5f)
                    if (alreadyPassed) {
                        gotoWaypoint(nxt.first, nxt.second, now, fromIdx = cIdx)
                        if (!routeValidated) routeVisitedCount++
                        skipped++
                    } else {
                        break
                    }
                }
            }

            if (skipped > 0) {
                if (!routeValidated && routeVisitedCount >= n) {
                    if (routeCleanLap) {
                        routeValidated = true
                        onStatusChanged("Rota validada ✓ Modo Rápido ⚡ (${cur.x},${cur.y})")
                        nextWpReadyTime = now + 60L
                        return
                    } else {
                        routeVisitedCount = 0
                        routeCleanLap = true
                    }
                }
                nextWpReadyTime = now + 40L
                val tag = if (routeValidated) "⚡" else "1ª"
                onStatusChanged("$tag WP ${currentWpIndex + 1}/$n (${dirTag()}) (${cur.x},${cur.y})")
                return
            }
        }

        // 2b) v114: Chegada SEM PAUSA! Ao alcançar um waypoint, avança imediatamente e já dispara
        // o passo para o próximo WP no MESMO frame (elimina os 14 freios de 0.5s na rota!).
        val hasMultiZ = activeWaypoints.any { it.wz != activeWaypoints[0].wz }
        var floorMatches = if (hasMultiZ) (wp.wz == cur.z) else (wp.wz == 0 || wp.wz == cur.z)
        var advancedHere = 0
        while (advancedHere < 3) {
            val isEndpointWp = (!isClosedLoopRoute()) && (idx == 0 || idx == n - 1)
            val nextPeek = if (n > 1) stepIndex(idx, wpDirection) else Pair(idx, wpDirection)
            val nextWpPeek = activeWaypoints[nextPeek.first]
            val isPortalEntryWp = (nextPeek.first != idx) && (
                nextWpPeek.wz != wp.wz ||
                    hypot((nextWpPeek.wx - wp.wx).toDouble(), (nextWpPeek.wy - wp.wy).toDouble()) > 14.0
                )
            val arrivalTol = when {
                isPortalEntryWp -> 0.55f
                isStraightThrough(idx) -> 1.05f
                isEndpointWp -> 0.55f
                else -> 0.60f
            }
            if (!(dist <= arrivalTol && floorMatches)) break
            advanceWaypoint(now)
            advancedHere++
            if (!routeValidated) {
                routeVisitedCount++
                if (routeVisitedCount >= n) {
                    if (routeCleanLap) {
                        routeValidated = true
                    } else {
                        routeVisitedCount = 0
                        routeCleanLap = true
                    }
                }
            }
            idx = currentWpIndex % n
            wp = activeWaypoints[idx]
            dx = wp.wx - cur.x.toFloat()
            dy = wp.wy - cur.y.toFloat()
            dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            floorMatches = if (hasMultiZ) (wp.wz == cur.z) else (wp.wz == 0 || wp.wz == cur.z)
            if (n <= 1) return
        }

        // Progresso real pela coordenada exata
        if (dist < wpBestDistTiles - 0.8f) {
            wpBestDistTiles = dist
            wpStartedAt = now
            wpStuckFrames = 0
            wpDetourCount = 0
        } else {
            wpStuckFrames++
        }

        // v125: Só considera segmento de PORTAL se o salto entre o waypoint anterior e o atual for > 14 tiles!
        val prevStepForPortal = if (n > 1) stepIndex(idx, -wpDirection) else Pair(idx, wpDirection)
        val prevWpForPortal = activeWaypoints[prevStepForPortal.first]
        val isRealPortalSegment = (prevStepForPortal.first != idx) && floorMatches && dist > 14.0f &&
            hypot((wp.wx - prevWpForPortal.wx).toDouble(), (wp.wy - prevWpForPortal.wy).toDouble()) > 14.0

        // v125: Verifica timeout ANTES do bloco de teleporte (impede ficar preso para sempre em "🌀 Entrando teleporte"!)
        val stuckLimitMs = when {
            !floorMatches -> 5500L
            isRealPortalSegment -> 4500L
            else -> 3800L
        }
        if ((now - wpStartedAt > stuckLimitMs || now - wpTotalStartedAt > 11000L) && n > 1) {
            routeCleanLap = false
            if (dist <= 2.4f && floorMatches) {
                advanceWaypoint(now)
                onStatusChanged("WP ${idx + 1}/$n ocupado → WP ${currentWpIndex + 1} (${dirTag()})")
            } else {
                var bestAheadIdx = -1
                var bestAheadDir = wpDirection
                var bestAheadD = Float.MAX_VALUE
                var probeIdx = idx
                var probeDir = wpDirection
                val maxProbe = (n - 1).coerceAtMost(8)
                for (stepNum in 1..maxProbe) {
                    val nxt = stepIndex(probeIdx, probeDir)
                    if (nxt.first == probeIdx) break
                    probeIdx = nxt.first
                    probeDir = nxt.second
                    val w = activeWaypoints[probeIdx]
                    if (hasMultiZ && w.wz != cur.z) continue
                    val d = hypot((w.wx - cur.x).toDouble(), (w.wy - cur.y).toDouble()).toFloat()
                    if (d <= 25f && d < bestAheadD) {
                        bestAheadD = d
                        bestAheadIdx = probeIdx
                        bestAheadDir = probeDir
                    }
                }
                if (bestAheadIdx >= 0 && (bestAheadD <= dist + 3.0f || dist > 20f)) {
                    gotoWaypoint(bestAheadIdx, bestAheadDir, now)
                    onStatusChanged("Avançando → WP ${bestAheadIdx + 1}/$n (${dirTag()})")
                } else {
                    advanceWaypoint(now)
                    onStatusChanged("WP ${idx + 1}/$n sem progresso → WP ${currentWpIndex + 1} (${dirTag()})")
                }
            }
            nextWpReadyTime = now + 110L
            return
        }

        // v125: Travessia segura de PORTAL AZUL / TELEPORTE (com escape garantido pelo timeout acima!)
        if (isRealPortalSegment) {
            val portalDir = detectNearbyBluePortalDir(frame)
            if (portalDir != null) {
                val ptP = getTouchpadTarget(portalDir, frame.width, frame.height)
                lastMoveAxisHorizontal = (portalDir == "L" || portalDir == "R")
                onTap(ptP.x, ptP.y, 115L)
                lastTapTime = now
                nextWpReadyTime = now + 360L
                onStatusChanged("🌀 Portal ($portalDir) → WP ${idx + 1}/$n (${wp.wx.toInt()},${wp.wy.toInt()})")
                return
            }
            val dEntry = hypot((prevWpForPortal.wx - cur.x).toDouble(), (prevWpForPortal.wy - cur.y).toDouble()).toFloat()
            if (prevWpForPortal.wz == cur.z && dEntry in 0.8f..14.0f) {
                val edx = prevWpForPortal.wx - cur.x.toFloat()
                val edy = prevWpForPortal.wy - cur.y.toFloat()
                val eDir = if (abs(edx) >= abs(edy)) (if (edx >= 0f) "R" else "L") else (if (edy >= 0f) "D" else "U")
                val ptE = getTouchpadTarget(eDir, frame.width, frame.height)
                onTap(ptE.x, ptE.y, 95L)
                lastTapTime = now
                nextWpReadyTime = now + 230L
                onStatusChanged("🌀 Aproximando portal ($eDir) (${cur.x},${cur.y})→(${prevWpForPortal.wx.toInt()},${prevWpForPortal.wy.toInt()})")
                return
            }
            if (dEntry <= 2.5f && sameCoordHits < 4) {
                val probeDirs = arrayOf("D", "U", "R", "L")
                val fbDir = probeDirs[(sameCoordHits % 4).coerceIn(0, 3)]
                sameCoordHits++
                val ptF = getTouchpadTarget(fbDir, frame.width, frame.height)
                onTap(ptF.x, ptF.y, 115L)
                lastTapTime = now
                nextWpReadyTime = now + 340L
                onStatusChanged("🌀 Entrando teleporte ($fbDir) → WP ${idx + 1}/$n")
                return
            }
            advanceWaypoint(now)
            nextWpReadyTime = now + 110L
            onStatusChanged("Sem portal → avançando WP ${currentWpIndex + 1}/$n (${dirTag()})")
            return
        }

        // 3) Navegação 100% D-Pad guiada por coordenadas exatas (X,Y,Z) do Google ML Kit:
        //    v115: Trava de obstáculo baseada em TEMPO REAL (sameTileSince >= 1.4s) + contagem,
        //    impedindo desvios falsos em campo aberto quando a animação do passo ainda está terminando!
        if (cur.x == lastDpadCoordX && cur.y == lastDpadCoordY) {
            sameCoordHits++
            if (sameTileSince == 0L) sameTileSince = now
        } else {
            lastDpadCoordX = cur.x
            lastDpadCoordY = cur.y
            sameCoordHits = 0
            sameTileSince = now
        }
        val stuckOnTileMs = if (sameTileSince > 0L) (now - sameTileSince) else 0L

        // v115: Só considera WP bloqueado após 6 tentativas paradas E >= 2.6s no mesmo tile
        if (sameCoordHits >= 6 && stuckOnTileMs >= 2600L && n > 1) {
            routeCleanLap = false
            sameCoordHits = 0
            sameTileSince = now
            wpDetourCount = 0
            advanceWaypoint(now)
            onStatusChanged("WP ${idx + 1}/$n bloqueado → WP ${currentWpIndex + 1} (${dirTag()})")
            nextWpReadyTime = now + 110L
            return
        }

        // v133: Se ficou preso no mesmo tile (>= 2 tentativas E >= 900ms), aprende o tile tentado como OBSTÁCULO
        // para o A* desviar imediatamente mantendo o personagem dentro da trilha gravada!
        if (sameCoordHits >= 2 && stuckOnTileMs >= 900L && lastSentPadDir.isNotEmpty() &&
            lastSentPadX == cur.x && lastSentPadY == cur.y && lastSentPadZ == cur.z
        ) {
            routeNavigator.markBlockedInDir(cur.x, cur.y, cur.z, lastSentPadDir, now, ttlMs = 20_000L)
        }

        // 1) Calcula rota ótima na Trilha SQM-a-SQM usando A* em memória
        val aStarStep = routeNavigator.computeStep(
            curX = cur.x,
            curY = cur.y,
            curZ = cur.z,
            targetX = wp.wx.toInt(),
            targetY = wp.wy.toInt(),
            targetZ = wp.wz,
            nowMs = now
        )

        val dir: String
        val goHorizontal: Boolean
        val straightRunSqms: Int
        val devFromTrail: Int
        val navNote: String

        if (aStarStep != null) {
            dir = aStarStep.dir
            goHorizontal = (dir == "L" || dir == "R")
            // Olhar à frente além do WP atual se os próximos WPs continuam na MESMA reta limpa!
            var lookaheadSqms = aStarStep.straightSqms
            if (aStarStep.straightSqms == aStarStep.pathLen && n > 1) {
                var scanIdx = idx
                var scanDir = wpDirection
                var lastWp = wp
                val moveSign = if (dir == "R" || dir == "D") 1f else -1f
                var stepsAhead = 0
                while (stepsAhead < 16) {
                    val nxt = stepIndex(scanIdx, scanDir)
                    if (nxt.first == scanIdx || nxt.second != scanDir) break
                    val nWp = activeWaypoints[nxt.first]
                    if (nWp.wz != lastWp.wz) break
                    val sDx = nWp.wx - lastWp.wx
                    val sDy = nWp.wy - lastWp.wy
                    val continuesStraight = if (goHorizontal) {
                        abs(sDy) <= 0.5f && (sDx * moveSign) > 0.5f
                    } else {
                        abs(sDx) <= 0.5f && (sDy * moveSign) > 0.5f
                    }
                    if (!continuesStraight) break
                    val extra = if (goHorizontal) abs(nWp.wx - lastWp.wx).toInt() else abs(nWp.wy - lastWp.wy).toInt()
                    lookaheadSqms += extra
                    lastWp = nWp
                    scanIdx = nxt.first
                    stepsAhead++
                }
            }
            straightRunSqms = lookaheadSqms.coerceAtLeast(1)
            devFromTrail = aStarStep.devFromTrail
            navNote = if (aStarStep.onTrail) "A*trilha" else "A*retorno"
        } else {
            val preferHorizontal = when {
                abs(dx) > abs(dy) -> true
                abs(dy) > abs(dx) -> false
                else -> !lastMoveAxisHorizontal
            }
            val useSecondaryAxis = (sameCoordHits >= 3 && stuckOnTileMs >= 1400L)
            if (useSecondaryAxis) {
                wpDetourCount++
                if (wpDetourCount > 2 && n > 1) {
                    routeCleanLap = false
                    sameCoordHits = 0
                    sameTileSince = now
                    wpDetourCount = 0
                    advanceWaypoint(now)
                    onStatusChanged("Parede no WP ${idx + 1}/$n → WP ${currentWpIndex + 1} (${dirTag()})")
                    nextWpReadyTime = now + 100L
                    return
                }
            }
            goHorizontal = if (useSecondaryAxis) !preferHorizontal else preferHorizontal
            dir = if (goHorizontal) {
                if (dx >= 0f) "R" else "L"
            } else {
                if (dy >= 0f) "D" else "U"
            }
            straightRunSqms = if (useSecondaryAxis) 1 else (if (goHorizontal) abs(dx).toInt() else abs(dy).toInt()).coerceAtLeast(1)
            devFromTrail = routeNavigator.distanceToTrail(cur.x, cur.y, cur.z)
            navNote = if (useSecondaryAxis) "desvio" else "direto"
        }

        val pt = getTouchpadTarget(dir, frame.width, frame.height)
        val holdPlan = routeNavigator.computeContinuousHold(
            straightSqms = straightRunSqms,
            hurActive = hurCurrentlyActive,
            autoAtkEnabled = isAutoAtkEnabled,
            sameCoordHits = sameCoordHits
        )
        val holdMs = holdPlan.holdMs
        val waitMs = holdPlan.waitMs

        // Registra telemetria de rota (CSV) + dados do passo para auto-calibração
        routeNavigator.recordTelemetry(
            nowMs = now,
            x = cur.x,
            y = cur.y,
            z = cur.z,
            wpIdx = idx + 1,
            dir = dir,
            holdMs = holdMs,
            msPerSqm = holdPlan.activeMsPerSqm,
            devFromTrail = devFromTrail,
            note = "$navNote(r$straightRunSqms)"
        )

        lastMoveAxisHorizontal = goHorizontal
        lastSentPadDir = dir
        lastSentPadX = cur.x
        lastSentPadY = cur.y
        lastSentPadZ = cur.z
        lastSentPadTime = now

        if (holdMs >= 75L) {
            lastStrideHoldMs = holdMs
            lastStrideCoordX = cur.x
            lastStrideCoordY = cur.y
            lastStrideHorizontal = goHorizontal
            lastStrideTime = now
        } else {
            lastStrideHoldMs = 0L
        }

        onTap(pt.x, pt.y, holdMs)
        lastTapTime = now
        nextWpReadyTime = now + waitMs
        val distStr = (Math.round(dist * 10f) / 10f).toString()
        val sqmSec = String.format(java.util.Locale.US, "%.1f", 1000f / holdPlan.activeMsPerSqm.coerceAtLeast(45f))
        onStatusChanged("⚡ WP ${idx + 1}/$n $dir x$straightRunSqms (${cur.x},${cur.y}) d$distStr | ${sqmSec}sq/s")
    }

    private fun handleWaypointStep(frame: Bitmap, now: Long, cameraMoved: Boolean) {
        if (activeWaypoints.isEmpty()) return
        if (now < nextWpReadyTime) return
        if (!canTap(now)) return

        val w = frame.width
        val h = frame.height
        val tileSize = h * 0.105f
        val charX = w * 0.50f
        val charY = h * 0.50f
        val n = activeWaypoints.size

        // Valida se a Hunt possui coordenadas v42 (se for Hunt antiga sem coords, avisa para regravar)
        // MODO v53: Coordenadas Globais (X, Y, Z) + Clique Direto no "Mapa" (Pathfinding Nativo do Kakele!)
        if (activeWaypoints.any { it.isGlobalCoord }) {
            handleBigMapWaypointStep(frame, now)
            return
        }

        val hasAnyCoords = activeWaypoints.any { it.hasCoords }
        if (!hasAnyCoords) {
            onStatusChanged("Hunt antiga! Regrave com ⏺ Gravar Rota")
            nextWpReadyTime = now + 1500L
            return
        }

        val live12 = extractFullMinimap12(frame)
        fun dirTag(): String = if (wpDirection >= 0) "▶" else "◀"

        // 1) INICIALIZAÇÃO: encontra em qual ponto da rota estamos (Minimapa Inteiro 12x12 ou última posição gravada)
        if (!wpInitialized) {
            wpInitialized = true
            val bestVisual = if (live12 != null) {
                matchFullMinimapUnique(live12, maxMad = 22f, minNcc = 0.50f)
            } else null

            if (bestVisual != null) {
                val bIdx = bestVisual.first
                val bMad = bestVisual.second
                val bWp = activeWaypoints[bIdx]
                livePosX = bWp.wx
                livePosY = bWp.wy
                hasLivePos = true

                val initDir = if (waypointPingPong && n > 1) {
                    if (bIdx == n - 1) -1 else 1
                } else 1

                // Se já estamos praticamente em cima do ponto (MAD < 15), mira direto no próximo!
                if (bMad < 15.5f && n > 1) {
                    val s = stepIndex(bIdx, initDir)
                    gotoWaypoint(s.first, s.second, now, fromIdx = bIdx)
                } else {
                    gotoWaypoint(bIdx, initDir, now, fromIdx = bIdx)
                }
                onStatusChanged("Rota iniciada (${dirTag()}) → WP ${currentWpIndex + 1}/$n")
            } else if (hasKnownStartPos) {
                // Ex.: o usuário acabou de gravar e apagou os 2 últimos pontos com ↩!
                // Usa a coordenada real onde ele parou e vai direto para o WP mais próximo!
                livePosX = knownStartX
                livePosY = knownStartY
                hasLivePos = true
                var nearIdx = 0
                var nearDist = Float.MAX_VALUE
                for (i in activeWaypoints.indices) {
                    val d = hypot((activeWaypoints[i].wx - livePosX).toDouble(), (activeWaypoints[i].wy - livePosY).toDouble()).toFloat()
                    if (d < nearDist) {
                        nearDist = d
                        nearIdx = i
                    }
                }
                val initDir = if (waypointPingPong && n > 1 && nearIdx == n - 1) -1 else 1
                gotoWaypoint(nearIdx, initDir, now, fromIdx = nearIdx)
                onStatusChanged("Indo ao WP ${nearIdx + 1}/$n (${dirTag()})...")
            } else {
                // Tenta uma busca mais ampla no minimapa inteiro antes de pedir aproximação
                val relaxed = if (live12 != null) {
                    matchFullMinimapBest(live12, activeWaypoints.indices, maxMad = 32f, minNcc = 0.35f)
                } else null
                if (relaxed != null) {
                    val bIdx = relaxed.first
                    val bWp = activeWaypoints[bIdx]
                    livePosX = bWp.wx
                    livePosY = bWp.wy
                    hasLivePos = true
                    val initDir = if (waypointPingPong && n > 1 && bIdx == n - 1) -1 else 1
                    val s = stepIndex(bIdx, initDir)
                    gotoWaypoint(s.first, s.second, now, fromIdx = bIdx)
                    onStatusChanged("Rota estimada (${dirTag()}) → WP ${currentWpIndex + 1}/$n")
                } else {
                    wpInitialized = false
                    onStatusChanged("Aproxime-se de 1 ponto da rota")
                    nextWpReadyTime = now + 800L
                    return
                }
            }
        }

        if (!hasLivePos) {
            wpInitialized = false
            return
        }

        var idx = currentWpIndex % n
        if (wpStartedAt == 0L) wpStartedAt = now
        if (wpTotalStartedAt == 0L) wpTotalStartedAt = now

        // 2) CORREÇÃO DE ÂNCORA PELO MINIMAPA INTEIRO (v48):
        //    - Se o alvo atual combina forte com o minimapa E (está perto OU é único na rota),
        //      zera o drift da odometria IMEDIATAMENTE (impede travar na escada com livePos=5.3 vs WP1=0.0!).
        //    - Também checa se chegamos em um marco único da ponta (WP 1 ou WP N) ou vizinho imediato.
        val preDist = hypot(
            (activeWaypoints[idx].wx - livePosX).toDouble(),
            (activeWaypoints[idx].wy - livePosY).toDouble()
        ).toFloat()
        if (live12 != null) {
            val targetWp = activeWaypoints[idx]
            val (tMad, tNcc) = compareFullMinimap12(live12, targetWp.tpl)
            val nearMatch = preDist <= 3.5f && tMad < 11.0f && tNcc >= 0.76f
            val uniqueMatch = tMad < 13.0f && tNcc >= 0.72f && isUniqueMinimapMatch(live12, idx, tMad, tNcc)
            if (nearMatch || uniqueMatch) {
                livePosX = targetWp.wx
                livePosY = targetWp.wy
                advanceWaypoint(now)
                nextWpReadyTime = now + 180L
                onStatusChanged("WP ${idx + 1}/$n ✓ → WP ${currentWpIndex + 1} (${dirTag()})")
                return
            }

        }

        val wp = activeWaypoints[idx]
        val dx = wp.wx - livePosX
        val dy = wp.wy - livePosY
        val distTiles = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        // 3) CHEGOU OU ULTRAPASSOU O PONTO (nunca pula WP de esquina parado nem em cascata!)
        var passedTarget = distTiles <= 1.85f
        if (!passedTarget && cameraMoved && prevWpIndex in 0 until n && prevWpIndex != idx) {
            val prevWp = activeWaypoints[prevWpIndex]
            val segX = wp.wx - prevWp.wx
            val segY = wp.wy - prevWp.wy
            val segLen = hypot(segX.toDouble(), segY.toDouble()).toFloat()
            if (segLen >= 1.2f) {
                val overDot = ((livePosX - wp.wx) * segX + (livePosY - wp.wy) * segY) / segLen
                if (overDot >= 0.10f && distTiles <= 3.0f) {
                    passedTarget = true
                }
            }
        }
        if (passedTarget) {
            advanceWaypoint(now)
            nextWpReadyTime = now + 180L
            onStatusChanged("WP ${idx + 1}/$n ✓ → WP ${currentWpIndex + 1} (${dirTag()})")
            return
        }

        fun f1(v: Float): String = (Math.round(v * 10f) / 10f).toString()
        val dbg = " d${f1(distTiles)} (${f1(livePosX)},${f1(livePosY)})>(${f1(wp.wx)},${f1(wp.wy)})"

        // Progresso real: diminuiu a distância em tiles até o ponto
        if (distTiles < wpBestDistTiles - 0.35f) {
            wpBestDistTiles = distTiles
            wpStartedAt = now
        }

        // Timeout por falta de progresso ou limite máximo: re-sincroniza pelo minimapa inteiro (sem limite curto se for único!)
        if (now - wpStartedAt > wpNoProgressTimeoutMs || now - wpTotalStartedAt > wpHardTimeoutMs) {
            if (live12 != null && now - lastWpFullScanTime >= 1500L) {
                lastWpFullScanTime = now
                // 1) Tenta primeiro casamento ÚNICO em qualquer ponto da rota (resolve drift de 5+ tiles na escada!)
                val resyncUnique = matchFullMinimapUnique(live12, maxMad = 22f, minNcc = 0.55f)
                val resync = resyncUnique ?: matchFullMinimapBest(live12, activeWaypoints.indices, maxMad = 18f, minNcc = 0.60f)?.takeIf {
                    hypot(
                        (activeWaypoints[it.first].wx - livePosX).toDouble(),
                        (activeWaypoints[it.first].wy - livePosY).toDouble()
                    ) <= 7.0
                }
                if (resync != null) {
                    val rIdx = resync.first
                    livePosX = activeWaypoints[rIdx].wx
                    livePosY = activeWaypoints[rIdx].wy
                    val recDir = if (waypointPingPong && n > 1 && rIdx == n - 1) -1 else if (waypointPingPong && n > 1 && rIdx == 0) 1 else wpDirection
                    val s = stepIndex(rIdx, recDir)
                    // Trava anti-loop: nunca volta para o MESMO WP que acabou de dar timeout na parede!
                    if (s.first != idx) {
                        gotoWaypoint(s.first, s.second, now, fromIdx = rIdx)
                        onStatusChanged("Re-sincronizado no WP ${rIdx + 1} → WP ${currentWpIndex + 1} (${dirTag()})")
                        return
                    }
                }
            }
            // Se não achou pelo minimapa e pulou o WP (ex.: encostado na parede do WP 1),
            // ajusta livePos para a coordenada do WP pulado se estava relativamente perto, evitando repetir a mesma parede
            if (distTiles <= 6.0f) {
                livePosX = wp.wx
                livePosY = wp.wy
            }
            advanceWaypoint(now)
            onStatusChanged("WP ${idx + 1} pulado$dbg → WP ${currentWpIndex + 1} (${dirTag()})")
            return
        }

        if (!cameraMoved) wpStuckFrames++ else { wpStuckFrames = 0; wpStuckTotal = 0 }

        val ux = dx / distTiles.coerceAtLeast(0.01f)
        val uy = dy / distTiles.coerceAtLeast(0.01f)

        val arrow = when {
            abs(ux) >= abs(uy) && ux > 0f -> "➡"
            abs(ux) >= abs(uy) -> "⬅"
            uy > 0f -> "⬇"
            else -> "⬆"
        }

        // 4) NAVEGAÇÃO UNIVERSAL v47:
        //    - Amostra piso estritamente DENTRO do tile do personagem (nunca aprende parede abaixo dos pés!)
        //    - Ignora a barra de vida/nome do próprio boneco ao checar linha livre para CIMA
        //    - Direção primeiro, distância depois e sem passo para trás (-minorDir removido)
        val floorPalette = sampleCurrentFloorColors(frame, charX, charY, tileSize)
        val baseStep = distTiles.coerceIn(1.1f, 3.2f)

        fun isPlayerNameOverlay(x: Float, y: Float): Boolean {
            return abs(x - charX) < tileSize * 0.72f &&
                y in (charY - tileSize * 1.48f)..(charY + tileSize * 0.12f)
        }

        fun isClearWalkLine(tx: Float, ty: Float): Boolean {
            if (isInsideUiExclusion(tx, ty, w, h)) return false
            if (!isUniversalWalkableTile(frame, tx.toInt(), ty.toInt(), floorPalette)) return false
            // Verifica o ponto médio entre o personagem e o clique (impede clicar através de quinas de paredes),
            // pulando a checagem apenas quando o ponto médio cai em cima do nome/barra de vida do próprio jogador!
            val mx = (charX + tx) * 0.5f
            val my = (charY + ty) * 0.5f
            if (!isPlayerNameOverlay(mx, my) && !isUniversalWalkableTile(frame, mx.toInt(), my.toInt(), floorPalette)) {
                return false
            }
            return true
        }

        // Eixos puros (X e Y) em direção ao destino — no Kakele corredores são ortogonais!
        val majorDirX = if (abs(ux) >= abs(uy)) (if (ux >= 0f) 1f else -1f) else 0f
        val majorDirY = if (abs(ux) >= abs(uy)) 0f else (if (uy >= 0f) 1f else -1f)
        val minorDirX = if (abs(ux) >= abs(uy)) 0f else (if (ux >= 0f) 1f else -1f)
        val minorDirY = if (abs(ux) >= abs(uy)) (if (uy >= 0f) 1f else -1f) else 0f

        // Se travou por 2+ frames (ex.: monstro passou na frente ou quina de parede):
        if (wpStuckFrames >= 2) {
            wpStuckTotal++
            if (wpStuckTotal >= 4 && distTiles <= 5.5f) {
                wpStuckTotal = 0
                livePosX = wp.wx
                livePosY = wp.wy
                advanceWaypoint(now)
                nextWpReadyTime = now + 180L
                onStatusChanged("WP ${idx + 1}/$n ✓ (esquina)$dbg → WP ${currentWpIndex + 1} (${dirTag()})")
                return
            }
            if (wpStuckFrames == 2 && (minorDirX != 0f || minorDirY != 0f)) {
                val tx = (charX + minorDirX * tileSize * 1.20f).coerceIn(w * 0.14f, w * 0.84f)
                val ty = (charY + minorDirY * tileSize * 1.20f).coerceIn(h * 0.14f, h * 0.78f)
                if (isClearWalkLine(tx, ty)) {
                    tapMap(now, tx, ty, jitter = 2f)
                    nextWpReadyTime = now + 700L
                    onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): alinhando $arrow$dbg")
                    return
                }
            }

            val dir = when {
                wpStuckFrames == 3 && (minorDirX != 0f || minorDirY != 0f) -> {
                    if (minorDirX != 0f) { if (minorDirX > 0f) "R" else "L" } else { if (minorDirY > 0f) "D" else "U" }
                }
                else -> {
                    if (majorDirX != 0f) { if (majorDirX > 0f) "R" else "L" } else { if (majorDirY > 0f) "D" else "U" }
                }
            }
            val pt = getTouchpadTarget(dir, w, h)
            onTap(pt.x, pt.y, 440L)
            lastTapTime = now
            nextWpReadyTime = now + 660L
            if (wpStuckFrames >= 4) wpStuckFrames = 0
            onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow (pad)$dbg")
            return
        }

        // Tier 1: DIREÇÃO primeiro, DISTÂNCIA depois (sem -minorDir para nunca clicar para trás/parede oposta!)
        val candidateDirs = arrayOf(
            Pair(ux, uy),
            Pair(majorDirX, majorDirY),
            Pair(minorDirX, minorDirY),
            Pair(ux * 0.92f - uy * 0.38f, ux * 0.38f + uy * 0.92f),
            Pair(ux * 0.92f + uy * 0.38f, -ux * 0.38f + uy * 0.92f)
        )
        val stepCandidates = floatArrayOf(baseStep, baseStep.coerceAtMost(2.0f), 1.15f)

        for ((rx, ry) in candidateDirs) {
            if (rx == 0f && ry == 0f) continue
            var lastTried = -1f
            for (curStep in stepCandidates) {
                if (abs(curStep - lastTried) < 0.25f) continue
                lastTried = curStep
                val tx = (charX + rx * tileSize * curStep).coerceIn(w * 0.14f, w * 0.84f)
                val ty = (charY + ry * tileSize * curStep).coerceIn(h * 0.14f, h * 0.78f)
                if (isClearWalkLine(tx, ty)) {
                    tapMap(now, tx, ty, jitter = 3f)
                    lastWpCmdDirX = rx
                    lastWpCmdDirY = ry
                    lastWpCmdTime = now
                    nextWpReadyTime = now + 720L
                    onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow$dbg")
                    return
                }
            }
        }

        // Tier 2: Se não houve linha de chão livre (ex.: transição de piso/ponte ou HUD cobrindo), usa D-Pad
        val dir = if (majorDirX != 0f) {
            if (majorDirX > 0f) "R" else "L"
        } else {
            if (majorDirY > 0f) "D" else "U"
        }
        val pt = getTouchpadTarget(dir, w, h)
        onTap(pt.x, pt.y, 400L)
        lastTapTime = now
        lastWpCmdDirX = when (dir) { "R" -> 1f; "L" -> -1f; else -> 0f }
        lastWpCmdDirY = when (dir) { "D" -> 1f; "U" -> -1f; else -> 0f }
        lastWpCmdTime = now
        nextWpReadyTime = now + 660L
        onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow (pad)$dbg")
    }

    /**
     * Amostra o piso ESTRITAMENTE DENTRO DO QUADRADO DO PERSONAGEM (|dx| <= 0,44 tile, dy em [-0,15..+0,42] tile).
     * Nunca cruza a borda (+/- 0,50 tile) para dentro de paredes vizinhas — mesmo encostado na parede de baixo!
     */
    private fun sampleCurrentFloorColors(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val raw = IntArray(12)
        var rawCount = 0
        val offsets = arrayOf(
            // Cantos inferiores internos do próprio tile (ao lado das botas, SEM sair do quadrado!)
            Pair(-0.42f, 0.36f), Pair(0.42f, 0.36f),
            Pair(-0.34f, 0.42f), Pair(0.34f, 0.42f),
            Pair(-0.22f, 0.42f), Pair(0.22f, 0.42f),
            // Laterais internas do próprio tile (ao lado das pernas/cintura)
            Pair(-0.42f, 0.18f), Pair(0.42f, 0.18f),
            Pair(-0.42f, 0.00f), Pair(0.42f, 0.00f),
            // Cantos superiores internos do próprio tile (ao lado dos ombros)
            Pair(-0.40f, -0.16f), Pair(0.40f, -0.16f)
        )
        for ((ox, oy) in offsets) {
            val sx = (charX + ox * tileSize).toInt().coerceIn(0, w - 1)
            val sy = (charY + oy * tileSize).toInt().coerceIn(0, h - 1)
            if (isInsideUiExclusion(sx.toFloat(), sy.toFloat(), w, h)) continue
            val p = bitmap.getPixel(sx, sy)
            if (isPureVoidBlack(p) || isTargetRed(p)) continue
            raw[rawCount++] = p
        }
        if (rawCount < 4) return raw.copyOf(rawCount)

        // Mantém apenas o cluster de cor dominante (piso real), descartando qualquer pixel do sprite do personagem
        var bestAnchor = raw[0]
        var bestPeers = -1
        for (i in 0 until rawCount) {
            val p = raw[i]
            val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
            var peers = 0
            for (j in 0 until rawCount) {
                val q = raw[j]
                val d = abs(r - Color.red(q)) + abs(g - Color.green(q)) + abs(b - Color.blue(q))
                if (d <= 55) peers++
            }
            if (peers > bestPeers) {
                bestPeers = peers
                bestAnchor = p
            }
        }
        val ar = Color.red(bestAnchor); val ag = Color.green(bestAnchor); val ab = Color.blue(bestAnchor)
        val filtered = IntArray(rawCount)
        var fCount = 0
        for (i in 0 until rawCount) {
            val q = raw[i]
            val d = abs(ar - Color.red(q)) + abs(ag - Color.green(q)) + abs(ab - Color.blue(q))
            if (d <= 62) filtered[fCount++] = q
        }
        return if (fCount >= 3) filtered.copyOf(fCount) else raw.copyOf(rawCount)
    }

    private fun isPureVoidBlack(pixel: Int): Boolean {
        return Color.red(pixel) < 14 && Color.green(pixel) < 14 && Color.blue(pixel) < 14
    }

    private fun isUniversalWalkableTile(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        floorPalette: IntArray
    ): Boolean {
        if (floorPalette.size < 3) return !isPureVoidBlack(bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1)))
        val w = bitmap.width
        val h = bitmap.height
        val checks = arrayOf(
            intArrayOf(0, 0),
            intArrayOf(-10, 0),
            intArrayOf(10, 0),
            intArrayOf(0, -10),
            intArrayOf(0, 10)
        )
        var floorHits = 0
        val neededPeers = (floorPalette.size / 2).coerceAtLeast(2)
        for (c in checks) {
            val px = (x + c[0]).coerceIn(0, w - 1)
            val py = (y + c[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isPureVoidBlack(p) || isTargetRed(p)) return false
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            var matchCount = 0
            for (s in floorPalette) {
                val diff = abs(r - Color.red(s)) + abs(g - Color.green(s)) + abs(b - Color.blue(s))
                if (diff <= 56) {
                    matchCount++
                    if (matchCount >= neededPeers) break
                }
            }
            if (matchCount >= neededPeers) floorHits++
        }
        return floorHits >= 4
    }

    private fun handleReturnToPenViaMinimap(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height

        when (returnViaMapStep) {
            0 -> {
                if (lastPigAttackTime > 0L && now - lastPigAttackTime >= noPigReturnTimeoutMs) {
                    if (!canTap(now)) return true
                    tapUiButton(now, w * 0.955f, h * 0.145f)
                    returnViaMapStep = 1
                    returnViaMapTime = now
                    hadLockedTarget = false
                    confirmedRedBox = false
                    onStatusChanged("30s sem porco: abrindo mapa...")
                    return true
                }
                return false
            }

            1 -> {
                if (now - returnViaMapTime < 900L) return true
                if (!canTap(now)) return true

                val penCenter = findBrownPenCenterOnBigMap(frame)
                if (penCenter != null) {
                    tapUiButton(now, penCenter.x, penCenter.y)
                    onStatusChanged("Voltando ao chiqueirinho...")
                } else {
                    tapUiButton(now, w * 0.955f, h * 0.145f)
                    onStatusChanged("Chiqueirinho fora do mapa, patrulhando...")
                }

                returnViaMapStep = 2
                returnViaMapTime = now
                lastPigAttackTime = now
                offsetX = 0f
                offsetY = 0f
                noPigSince = 0L
                return true
            }

            2 -> {
                if (now - returnViaMapTime < 3000L) {
                    return true
                }
                returnViaMapStep = 0
                onStatusChanged("Procurando Porco...")
                return false
            }
        }
        return false
    }

    private fun findBrownPenCenterOnBigMap(frame: Bitmap): PointF? {
        val w = frame.width
        val h = frame.height

        val x0 = (w * 0.28f).toInt()
        val x1 = (w * 0.72f).toInt()
        val y0 = (h * 0.18f).toInt()
        val y1 = (h * 0.82f).toInt()

        val step = 12
        val halfWin = 36

        var bestScore = 0
        var bestX = 0f
        var bestY = 0f

        var y = y0 + halfWin
        while (y <= y1 - halfWin) {
            var x = x0 + halfWin
            while (x <= x1 - halfWin) {
                var hits = 0
                var wy = y - halfWin
                while (wy <= y + halfWin) {
                    var wx = x - halfWin
                    while (wx <= x + halfWin) {
                        if (isMapBrownPen(frame.getPixel(wx, wy))) {
                            hits++
                        }
                        wx += 12
                    }
                    wy += 12
                }
                if (hits > bestScore) {
                    bestScore = hits
                    bestX = x.toFloat()
                    bestY = y.toFloat()
                }
                x += step * 2
            }
            y += step * 2
        }

        return if (bestScore >= 22) PointF(bestX, bestY) else null
    }

    private fun isMapBrownPen(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 140..210 && g in 80..140 && b in 25..78 && (r - g) in 42..85 && (g - b) in 38..82
    }

    private fun checkAndDismissCaptcha(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height

        // Varre a região central procurando o botão amarelo/laranja "Não Estou Trapaceando"
        val sx0 = (w * 0.34f).toInt()
        val sx1 = (w * 0.66f).toInt()
        val sy0 = (h * 0.44f).toInt()
        val sy1 = (h * 0.64f).toInt()

        var sumX = 0L
        var sumY = 0L
        var minY = h
        var maxY = 0
        var minX = w
        var maxX = 0
        var yoCount = 0

        for (y in sy0 until sy1 step 6) {
            for (x in sx0 until sx1 step 8) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                // Botão amarelo/laranja vivo do Kakele
                if (r > 185 && g in 85..245 && b < 78 && (r - b) > 125) {
                    sumX += x
                    sumY += y
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    yoCount++
                }
            }
        }

        // Precisa formar uma faixa retangular larga o suficiente (botão do Captcha)
        if (yoCount < 90 || (maxX - minX) < (w * 0.10f).toInt() || (maxY - minY) < (h * 0.025f).toInt()) {
            return false
        }

        val btnCx = (sumX / yoCount).toFloat()
        val btnCy = (sumY / yoCount).toFloat()

        // Confirma o fundo cinza-escuro da janela "Captcha" logo acima do botão
        val hdrY0 = (minY - (h * 0.095f).toInt()).coerceAtLeast(0)
        val hdrY1 = (minY - (h * 0.015f).toInt()).coerceAtLeast(hdrY0 + 2)
        val hdrX0 = minX.coerceIn(0, w - 1)
        val hdrX1 = maxX.coerceIn(hdrX0 + 2, w - 1)

        var hdrTotal = 0
        var hdrDarkGray = 0
        for (y in hdrY0 until hdrY1 step 6) {
            for (x in hdrX0 until hdrX1 step 8) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                hdrTotal++
                if (r in 18..92 && g in 18..92 && b in 18..92 && abs(r - g) <= 18 && abs(g - b) <= 18) {
                    hdrDarkGray++
                }
            }
        }
        if (hdrTotal == 0 || (hdrDarkGray.toFloat() / hdrTotal) < 0.38f) return false

        if (now - lastCaptchaTapTime >= 1500L) {
            tapUiButton(now, btnCx, btnCy)
            lastCaptchaTapTime = now
            onStatusChanged("Captcha respondido!")
        }
        return true
    }

    private fun checkAndRenewHur(frame: Bitmap, now: Long): Boolean {
        // v128: Nunca clica no chão vazio se o Botão Hur (Aceleração) não estiver calibrado!
        if (hurButton.x <= 0f || hurButton.y <= 0f) {
            emitHurStatus("Calibre")
            return false
        }
        val elapsed = now - lastHurCastTime
        if (lastHurCastTime > 0L && elapsed < hurDurationMs) {
            val remSec = ((hurDurationMs - elapsed + 999L) / 1000L).coerceAtLeast(1L)
            emitHurStatus("${remSec}s")
            return false
        }

        if (now - lastAnySpellCastTime < spellGlobalCooldownMs) {
            emitHurStatus("CD...")
            return false
        }

        // v128: Usa folga de 100ms (igual ao Combo Ataque) para Auto Atk / Waypoints nunca travarem o Hur!
        if ((now - lastTapTime) >= 100L) {
            tapHurButton(frame, now)
            lastAnySpellCastTime = now
            val sec = (hurDurationMs / 1000L).coerceAtLeast(1L)
            emitHurStatus("${sec}s")
            onStatusChanged("⚡ Hur (Aceleração) renovado (${sec}s)")
            return true
        }
        return false
    }

    private fun checkAndRenewAtkS(frame: Bitmap, now: Long): Boolean {
        val elapsed = now - lastAtkSCastTime
        if (lastAtkSCastTime > 0L && elapsed < atkSDurationMs) {
            val remSec = ((atkSDurationMs - elapsed + 999L) / 1000L).coerceAtLeast(1L)
            emitAtkSStatus("${remSec}s")
            return false
        }

        if (now - lastAnySpellCastTime < spellGlobalCooldownMs) {
            emitAtkSStatus("CD...")
            return false
        }

        if (canTap(now)) {
            tapAtkSButton(frame, now)
            lastAnySpellCastTime = now
            emitAtkSStatus("24s")
            return true
        }
        return false
    }

    private fun isHurBuffVisible(frame: Bitmap): Boolean {
        val w = frame.width
        val h = frame.height
        val x0 = (w * 0.095f).toInt()
        val x1 = (w * 0.275f).toInt()
        val y0 = (h * 0.115f).toInt()
        val y1 = (h * 0.195f).toInt()
        var hits = 0
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r < 85 && g in 55..165 && b > 188 && (b - r) >= 115 && (b - g) >= 50) {
                    hits++
                    if (hits >= 30) return true
                }
            }
        }
        return false
    }

    /**
     * v129: Se o ponto da Aceleração (Hur) estiver sobreposto ao bonequinho de Perseguir (canto inferior direito)
     * enquanto o bonequinho estiver visível na tela, desloca o clique para o canto superior esquerdo seguro da magia
     * para NUNCA desativar o bonequinho vermelho por acidente!
     */
    fun safeHurTapPoint(frame: Bitmap, pt: PointF): PointF {
        val w = frame.width.toFloat()
        val h = frame.height.toFloat()
        if (pt.x >= w * 0.885f && pt.y >= h * 0.875f && detectChaseButtonState(frame) != ChaseState.HIDDEN) {
            return PointF(minOf(pt.x, w * 0.888f), minOf(pt.y, h * 0.855f))
        }
        return pt
    }

    private fun tapHurButton(frame: Bitmap, now: Long) {
        if (hurButton.x <= 0f || hurButton.y <= 0f) return
        val rawPt = resolveButtonPosition(frame, "hurBtn", now)
        if (rawPt.x > 0f && rawPt.y > 0f) {
            val pt = safeHurTapPoint(frame, rawPt)
            tapUiButton(now, pt.x, pt.y)
            lastHurCastTime = now
        }
    }

    private fun tapAtkSButton(frame: Bitmap, now: Long) {
        val pt = resolveButtonPosition(frame, "atkSBtn", now, 0.644f, 0.892f)
        tapUiButton(now, pt.x, pt.y)
        lastAtkSCastTime = now
    }

    private fun pickAndLockNextPig(
        frame: Bitmap,
        allPigs: List<PigTarget>,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float,
        exclude: PigTarget? = null,
        statusPrefix: String = ""
    ): Boolean {
        val candidates = allPigs.filter { pig ->
            if (exclude != null && hypot((pig.x - exclude.x).toDouble(), (pig.y - exclude.y).toDouble()) < tileSize * 0.7f) {
                false
            } else {
                !isSpotBlacklisted(pig.x, pig.y, tileSize)
            }
        }
        if (candidates.isEmpty()) return false

        val best = candidates.firstOrNull { !it.behindFence } ?: candidates.first()

        if (!canTap(now)) return true

        tapMap(now, best.x, best.y, jitter = 3f)
        lastLockTapTime = now
        lastActionTime = now
        lastProgressTime = now
        bestApproachDist = best.dist
        lastLockedDist = best.dist
        hadLockedTarget = true
        lastPigAttackTime = now
        meleeSince = 0L
        noPigSince = 0L
        lastPatrolTapTime = 0L
        lastPatrolVecX = 0f; lastPatrolVecY = 0f

        val walkedRatio = ((best.dist - tileSize).coerceAtLeast(0f) / best.dist.coerceAtLeast(1f))
        chaseVecX = ((best.x - charX) * walkedRatio) / tileSize
        chaseVecY = ((best.y - charY) * walkedRatio) / tileSize

        onStatusChanged("${statusPrefix}Indo no Porco!")
        return true
    }

    private fun doPatrolStep(
        frame: Bitmap,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float
    ) {
        if (!canTap(now)) return
        currentState = State.PATROL

        val dest = findCleanPatrolTile(frame, charX, charY, tileSize)
        if (dest != null) {
            tapMap(now, dest.x, dest.y, jitter = 4f)
            lastActionTime = now
            lastPatrolTapTime = now
            onStatusChanged("Patrulhando (${dirLabel(patrolDirIdx)})...")
        } else {
            patrolDirIdx = (patrolDirIdx + 1) % patrolDirs.size
            sameDirSteps = 0
            lastActionTime = now
            onStatusChanged("Procurando Porco...")
        }
    }

    /**
     * Verifica se o bonequinho de Perseguir (lado esquerdo, abaixo das barras HP/MP/XP)
     * está VERMELHO (ligado) em vez de AZUL/VERDE (desligado).
     */
    /**
     * v129: Detector real de 4 estados do bonequinho de Perseguir do Kakele (canto inferior direito, ao lado do chat [...]):
     * - RED    = Perseguindo monstros (RGB real ~213,90,95 — antes falhava por exigir G<75 e B<75!)
     * - BLUE   = Follow (seguindo amigo/alvo)
     * - GRAY   = Neutro / parado
     * - HIDDEN = Nenhum alvo selecionado (bonequinho não aparece na tela — nunca clica!)
     */
    fun detectChaseButtonState(bitmap: Bitmap): ChaseState {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 300 || h < 200) return ChaseState.HIDDEN

        val validChaseCal = chaseButton.x >= w * 0.70f && chaseButton.y >= h * 0.70f
        val cx = if (validChaseCal) chaseButton.x.toInt() else (w * 0.916f).toInt()
        val cy = if (validChaseCal) chaseButton.y.toInt() else (h * 0.935f).toInt()
        val rx = (w * 0.024f).toInt().coerceAtLeast(12)
        val ry = (h * 0.052f).toInt().coerceAtLeast(12)

        val minX = (cx - rx).coerceIn(0, w - 1)
        val maxX = (cx + rx).coerceIn(0, w - 1)
        val minY = (cy - ry).coerceIn(0, h - 1)
        val maxY = (cy + ry).coerceIn(0, h - 1)

        val step = ((rx * 2) / 24).coerceIn(2, 5)
        var redHits = 0
        var blueHits = 0
        var grayHits = 0
        var darkOutlineHits = 0
        var total = 0

        var y = minY
        while (y <= maxY) {
            var x = minX
            while (x <= maxX) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                total++
                if (r <= 40 && g <= 40 && b <= 40) {
                    darkOutlineHits++
                } else if (r >= 120 && (r - g) >= 35 && (r - b) >= 35) {
                    // v135: Calibrado via bateria frame-a-frame nos vídeos reais (recupera vermelho escuro/comprimido sem falso positivo)
                    redHits++
                } else if (b >= 130 && (b - r) >= 40 && (b - g) >= 15) {
                    blueHits++
                } else if (r in 75..195 && g in 75..195 && b in 75..195 &&
                    abs(r - g) <= 20 && abs(g - b) <= 20
                ) {
                    grayHits++
                }
                x += step
            }
            y += step
        }

        if (total < 20) return ChaseState.HIDDEN
        val redRatio = redHits.toFloat() / total.toFloat()
        val blueRatio = blueHits.toFloat() / total.toFloat()
        val grayRatio = grayHits.toFloat() / total.toFloat()
        val darkRatio = darkOutlineHits.toFloat() / total.toFloat()

        // Todo estado do bonequinho tem contorno preto forte (>= 4% da caixa)
        if (darkRatio < 0.04f) return ChaseState.HIDDEN
        return when {
            redRatio >= 0.08f && redHits > blueHits -> ChaseState.RED
            blueRatio in 0.08f..0.55f && blueHits > redHits -> ChaseState.BLUE
            grayRatio >= 0.08f -> ChaseState.GRAY
            else -> ChaseState.HIDDEN
        }
    }

    private fun isChaseModeActive(bitmap: Bitmap): Boolean =
        detectChaseButtonState(bitmap) == ChaseState.RED

    private fun tapChaseButton(frame: Bitmap, now: Long) {
        val validChaseCal = chaseButton.x >= frame.width * 0.70f && chaseButton.y >= frame.height * 0.70f
        val tx = if (validChaseCal) chaseButton.x else frame.width * 0.916f
        val ty = if (validChaseCal) chaseButton.y else frame.height * 0.935f
        tapUiButton(now, tx, ty)
        lastChaseTapTime = now
    }

    private fun blacklistSpot(x: Float, y: Float, untilMs: Long) {
        ignoredSpots.add(IgnoredSpot(x, y, untilMs))
    }

    private fun isSpotBlacklisted(x: Float, y: Float, tileSize: Float): Boolean {
        val radius = tileSize * 1.75f
        return ignoredSpots.any { hypot((it.x - x).toDouble(), (it.y - y).toDouble()) < radius }
    }

    private fun registerKill() {
        offsetX += chaseVecX
        offsetY += chaseVecY
        chaseVecX = 0f
        chaseVecY = 0f
        noPigSince = 0L
    }

    private fun dirTowardHome(): Int {
        var best = patrolDirIdx
        var bestDot = -Float.MAX_VALUE
        for (i in patrolDirs.indices) {
            val (dx, dy) = patrolDirs[i]
            val dot = dx * (-offsetX) + dy * (-offsetY)
            if (dot > bestDot) {
                bestDot = dot
                best = i
            }
        }
        return best
    }

    private fun oppositeDir(idx: Int): Int = when (idx) {
        0 -> 2
        1 -> 3
        2 -> 0
        3 -> 1
        4 -> 7
        5 -> 6
        6 -> 5
        7 -> 4
        else -> -1
    }

    private fun nextNonOppositeDir(idx: Int): Int {
        return if (idx < 4) (idx + 1) % 4 else (idx + 1) % patrolDirs.size
    }

    private fun dirLabel(idx: Int): String = when (idx) {
        0 -> "Cima"
        1 -> "Esq"
        2 -> "Baixo"
        3 -> "Dir"
        else -> "Diag"
    }

    private fun captureFrameSignature(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val xs = floatArrayOf(0.30f, 0.38f, 0.62f, 0.70f, 0.80f)
        val ys = floatArrayOf(0.24f, 0.32f, 0.38f, 0.62f, 0.70f, 0.78f)
        val sig = IntArray(xs.size * ys.size)
        var i = 0
        for (yf in ys) {
            val py = (h * yf).toInt().coerceIn(0, h - 1)
            for (xf in xs) {
                val px = (w * xf).toInt().coerceIn(0, w - 1)
                sig[i++] = bitmap.getPixel(px, py)
            }
        }
        return sig
    }

    private fun hasCameraMoved(prev: IntArray, curr: IntArray): Boolean {
        if (prev.size != curr.size) return true
        var changed = 0
        var valid = 0
        for (i in prev.indices) {
            val p1 = prev[i]
            val p2 = curr[i]
            // Ignora pontos sobre água animada (ondas mudam pixel mesmo parado)
            if (isWater(p1) && isWater(p2)) continue
            valid++
            val diff = abs(Color.red(p1) - Color.red(p2)) +
                abs(Color.green(p1) - Color.green(p2)) +
                abs(Color.blue(p1) - Color.blue(p2))
            if (diff > 36) changed++
        }
        val needed = (valid / 3).coerceAtLeast(6)
        return changed >= needed
    }

    private fun isCharOnBrownGround(bitmap: Bitmap, charX: Float, charY: Float, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val d = (tileSize * 0.72f).toInt()
        val offsets = arrayOf(
            intArrayOf(-d, 0), intArrayOf(d, 0),
            intArrayOf(0, -d), intArrayOf(0, d),
            intArrayOf(-d, -d), intArrayOf(d, -d),
            intArrayOf(-d, d), intArrayOf(d, d)
        )
        var brown = 0
        var green = 0
        for (o in offsets) {
            val px = (charX.toInt() + o[0]).coerceIn(0, w - 1)
            val py = (charY.toInt() + o[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isBrownGround(p)) brown++
            else if (isGreenGrass(p)) green++
        }
        return brown >= 3 && brown >= green
    }

    internal fun hasFenceBetween(
        bitmap: Bitmap,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        tileSize: Float
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val dx = x2 - x1
        val dy = y2 - y1
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < tileSize * 1.15f) return false

        val startDist = tileSize * 0.75f
        val endDist = dist - tileSize * 0.60f
        if (endDist <= startDist) return false

        val perpX = -dy / dist
        val perpY = dx / dist
        val laneOffsets = floatArrayOf(-16f, 0f, 16f)

        val steps = ((endDist - startDist) / 8f).toInt().coerceAtLeast(4)
        var fenceHits = 0
        var waterHits = 0
        var wallHits = 0
        for (i in 0..steps) {
            val d = startDist + (endDist - startDist) * (i.toFloat() / steps)
            val bx = x1 + (dx / dist) * d
            val by = y1 + (dy / dist) * d
            var flatLightWallInSlice = 0
            for (off in laneOffsets) {
                val sx = (bx + perpX * off).toInt().coerceIn(0, w - 1)
                val sy = (by + perpY * off).toInt().coerceIn(0, h - 1)
                val p = bitmap.getPixel(sx, sy)
                if (isWoodenFence(p)) {
                    fenceHits++
                    if (fenceHits >= 6) return true
                } else if (isWater(p) || isPureVoidBlack(p)) {
                    waterHits++
                    if (waterHits >= 5) return true
                } else {
                    // v125: Parede lisa cinza-claro de casa no Kakele (RGB ~152..198 muito uniforme, diferente do calçamento!)
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    if (r in 152..198 && g in 152..198 && b in 152..204 &&
                        abs(r - g) <= 10 && abs(g - b) <= 12
                    ) {
                        flatLightWallInSlice++
                    }
                }
            }
            if (flatLightWallInSlice == laneOffsets.size) {
                wallHits++
                if (wallHits >= 3) return true
            }
        }
        return false
    }

    /**
     * v125: Detecta a faixa escura de aviso no rodapé central do Kakele ("Não é possível chegar lá.")
     * para descartar instantaneamente monstros presos dentro de casas ou atrás de paredes.
     */
    private fun hasUnreachableToast(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 300 || h < 200) return false
        val x0 = (w * 0.42f).toInt()
        val x1 = (w * 0.58f).toInt()
        val y0 = (h * 0.895f).toInt()
        val y1 = (h * 0.945f).toInt()
        val stepX = (w / 180).coerceAtLeast(3)
        val stepY = (h / 160).coerceAtLeast(2)
        var darkBg = 0
        var whiteTxt = 0
        var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r <= 48 && g <= 48 && b <= 54) darkBg++
                else if (r >= 210 && g >= 210 && b >= 210 && abs(r - b) <= 20) whiteTxt++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 20 && darkBg >= (total * 0.42f).toInt() && whiteTxt >= 4
    }

    /**
     * v134: Verifica se um ponto (espada azul, magia ou mob) está coberto pela janela "Mapa" aberta.
     * Janela de 12s (mesmo TTL de mapVisible) evita que durante combates de 5-10s o bot volte a clicar
     * dentro do Mapa e dispare "Não é possível chegar lá." em loop!
     */
    fun isPointCoveredByOpenMapa(x: Float, y: Float, now: Long = System.currentTimeMillis()): Boolean {
        if (mapaWinRight <= mapaWinLeft || mapaWinBottom <= mapaWinTop) return false
        if ((now - lastMapaSeenTime) >= 12_000L) return false
        return x in mapaWinLeft..mapaWinRight && y in mapaWinTop..mapaWinBottom
    }

    internal fun setMapaBoundsForTest(left: Float, top: Float, right: Float, bottom: Float, seenAtMs: Long) {
        mapaWinLeft = left
        mapaWinTop = top
        mapaWinRight = right
        mapaWinBottom = bottom
        lastMapaSeenTime = seenAtMs
    }

    private fun isInsideUiExclusion(x: Float, y: Float, w: Int, h: Int): Boolean {
        if (hudRight > hudLeft && hudBottom > hudTop) {
            if (x in hudLeft..hudRight && y in hudTop..hudBottom) return true
        }
        if (isPointCoveredByOpenMapa(x, y, System.currentTimeMillis())) return true
        if (x < w * 0.28f && y < h * 0.20f) return true
        if (x < w * 0.11f && y < h * 0.44f) return true
        if (x < w * 0.24f && y > h * 0.62f) return true
        if (x > w * 0.88f && y < h * 0.25f) return true
        if (x > w * 0.78f && y > h * 0.56f) return true
        if (y > h * 0.75f && x > w * 0.24f && x < w * 0.78f) return true
        return false
    }

    private fun findCleanPatrolTile(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        val tooFar = hypot(offsetX.toDouble(), offsetY.toDouble()) > leashTiles
        if (tooFar) {
            patrolDirIdx = dirTowardHome()
            sameDirSteps = 0
        } else if (sameDirSteps >= 4) {
            patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
            sameDirSteps = 0
        }

        val forbiddenRev = if (tooFar) -1 else oppositeDir(lastMovedDirIdx)
        val onBrown = isCharOnBrownGround(bitmap, charX, charY, tileSize)
        val brownPreferences = if (onBrown) booleanArrayOf(true, false) else booleanArrayOf(false)

        for (preferBrown in brownPreferences) {
            for (allowReverse in booleanArrayOf(false, true)) {
                for (attempt in patrolDirs.indices) {
                    val idx = (patrolDirIdx + attempt) % patrolDirs.size
                    if (!allowReverse && idx == forbiddenRev) continue

                    val (dx, dy) = patrolDirs[idx]
                    for (scale in floatArrayOf(1.0f, 0.78f, 0.60f)) {
                        val tx = (charX + dx * scale * tileSize).coerceIn(bitmap.width * 0.12f, bitmap.width * 0.86f)
                        val ty = (charY + dy * scale * tileSize).coerceIn(bitmap.height * 0.10f, bitmap.height * 0.82f)
                        if (isInsideUiExclusion(tx, ty, bitmap.width, bitmap.height)) continue

                        if (!isCleanWalkableTile(bitmap, tx.toInt(), ty.toInt(), preferBrown)) continue
                        if (hasFenceBetween(bitmap, charX, charY, tx, ty, tileSize)) continue

                        if (idx == patrolDirIdx) {
                            sameDirSteps++
                        } else {
                            patrolDirIdx = idx
                            sameDirSteps = 1
                        }
                        lastMovedDirIdx = idx
                        lastPatrolVecX = (tx - charX) / tileSize
                        lastPatrolVecY = (ty - charY) / tileSize
                        offsetX += lastPatrolVecX
                        offsetY += lastPatrolVecY
                        return PointF(tx, ty)
                    }
                }
            }
        }
        return null
    }

    private fun findAllPigs(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): List<PigTarget> {
        val w = bitmap.width
        val h = bitmap.height

        val startX = (w * 0.08f).toInt()
        val endX = (w * 0.90f).toInt()
        val startY = (h * 0.04f).toInt()
        val endY = (h * 0.86f).toInt()

        val found = mutableListOf<PigTarget>()
        val minClusterDist = tileSize * 0.65f
        val step = 5

        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                if (isInsideUiExclusion(x.toFloat(), y.toFloat(), w, h)) continue

                val pixel = bitmap.getPixel(x, y)
                if (!isPigPink(pixel)) continue
                if (!isPigPink(bitmap.getPixel((x + 4).coerceAtMost(w - 1), y))) continue

                if (found.any { abs(it.x - x) < minClusterDist && abs(it.y - y) < minClusterDist }) {
                    continue
                }

                var sumX = 0f
                var sumY = 0f
                var count = 0
                val boxR = (tileSize * 0.42f).toInt()
                val minX = (x - boxR).coerceAtLeast(0)
                val maxX = (x + boxR).coerceAtMost(w - 1)
                val minY = (y - boxR).coerceAtLeast(0)
                val maxY = (y + boxR).coerceAtMost(h - 1)

                for (py in minY..maxY step 4) {
                    for (px in minX..maxX step 4) {
                        if (isPigPink(bitmap.getPixel(px, py))) {
                            sumX += px
                            sumY += py
                            count++
                        }
                    }
                }

                if (count < 6) continue

                val cx = sumX / count
                val cy = (sumY / count + tileSize * 0.08f).coerceAtMost(h - 1f)

                val dist = hypot((cx - charX).toDouble(), (cy - charY).toDouble()).toFloat()
                if (dist < tileSize * 0.45f) continue

                if (!hasValidGroundAround(bitmap, cx.toInt(), cy.toInt(), tileSize)) continue

                val locked = hasTrueRedTargetBox(bitmap, cx.toInt(), cy.toInt(), tileSize)
                val behindFence = hasFenceBetween(bitmap, charX, charY, cx, cy, tileSize)
                found.add(PigTarget(cx, cy, dist, locked, behindFence))
            }
        }

        found.sortBy { it.dist }
        return found
    }

    private fun hasValidGroundAround(bitmap: Bitmap, x: Int, y: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val d = (tileSize * 0.44f).toInt()
        val offsets = arrayOf(
            intArrayOf(0, d), intArrayOf(0, -d),
            intArrayOf(-d, 0), intArrayOf(d, 0),
            intArrayOf(-d, d), intArrayOf(d, d)
        )
        var hits = 0
        for (o in offsets) {
            val px = (x + o[0]).coerceIn(0, w - 1)
            val py = (y + o[1]).coerceIn(0, h - 1)
            if (isValidGround(bitmap.getPixel(px, py))) {
                hits++
                if (hits >= 1) return true
            }
        }
        return false
    }

    internal fun hasTrueRedTargetBox(bitmap: Bitmap, cx: Int, cy: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        // v131: Quadrado de mira do Kakele é OCO por dentro! Rejeita tapetes/bandeiras/rosas vermelhas sólidas!
        val inR = (tileSize * 0.22f).toInt().coerceAtLeast(4)
        val inStep = (inR / 2).coerceAtLeast(2)
        var inRed = 0
        var inTot = 0
        var iy = (cy - inR).coerceAtLeast(0)
        val iyEnd = (cy + inR).coerceAtMost(h - 1)
        val ixStart = (cx - inR).coerceAtLeast(0)
        val ixEnd = (cx + inR).coerceAtMost(w - 1)
        while (iy <= iyEnd) {
            var ix = ixStart
            while (ix <= ixEnd) {
                inTot++
                if (isTargetRed(bitmap.getPixel(ix, iy))) inRed++
                ix += inStep
            }
            iy += inStep
        }
        if (inTot > 0 && (inRed.toFloat() / inTot.toFloat()) > 0.25f) return false

        val minR = (tileSize * 0.34f).toInt()
        val maxR = (tileSize * 0.62f).toInt()
        val dSpan = (tileSize * 0.25f).toInt().coerceAtLeast(10)
        val dStep = (dSpan / 6).coerceAtLeast(2)
        var vSides = 0
        var hSides = 0

        if (hasContinuousRedEdge(bitmap, (cx - maxR).coerceAtLeast(0), (cx - minR).coerceAtLeast(0), cy, verticalEdge = true, dSpan = dSpan, dStep = dStep)) {
            vSides++
        }
        if (hasContinuousRedEdge(bitmap, (cx + minR).coerceAtMost(w - 1), (cx + maxR).coerceAtMost(w - 1), cy, verticalEdge = true, dSpan = dSpan, dStep = dStep)) {
            vSides++
        }
        if (hasContinuousRedEdge(bitmap, (cy + minR).coerceAtMost(h - 1), (cy + maxR).coerceAtMost(h - 1), cx, verticalEdge = false, dSpan = dSpan, dStep = dStep)) {
            hSides++
        }
        if (hasContinuousRedEdge(bitmap, (cy - maxR).coerceAtLeast(0), (cy - minR).coerceAtLeast(0), cx, verticalEdge = false, dSpan = dSpan, dStep = dStep)) {
            hSides++
        }

        return vSides >= 1 && hSides >= 1
    }

    private fun hasContinuousRedEdge(
        bitmap: Bitmap,
        start: Int,
        end: Int,
        centerAlong: Int,
        verticalEdge: Boolean,
        dSpan: Int = 24,
        dStep: Int = 4
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        for (coord in start..end step 2) {
            var redCount = 0
            var d = -dSpan
            while (d <= dSpan) {
                val px = if (verticalEdge) coord else (centerAlong + d).coerceIn(0, w - 1)
                val py = if (verticalEdge) (centerAlong + d).coerceIn(0, h - 1) else coord
                if (isTargetRed(bitmap.getPixel(px, py))) redCount++
                d += dStep
            }
            if (redCount >= 7) return true
        }
        return false
    }

    internal fun isTargetRed(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // v130: Vermelho real da borda de alvo no Kakele (RGB ~146..164, 40, 30 — antes r > 205 nunca batia!)
        return r >= 130 && g <= 68 && b <= 68 && (r - g) >= 75 && (r - b) >= 75
    }

    private fun isPigPink(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 195 && g in 95..185 && b in 115..200 && r > b + 8 && (r - g) > 35 && (b - g) > 8
    }

    private fun isBrownGround(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 130..255 && g in 70..215 && b in 12..145 && (r - g) in 38..85 && (g - b) >= 42
    }

    private fun isGreenGrass(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g in 110..225 && (g - r) >= 42 && (g - b) >= 60
    }

    private fun isWoodenFence(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 115..195 && g in 36..72 && b <= 22 && (r - g) >= 75
    }

    private fun isRedCaveFloor(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Piso vermelho/bordô de cavernas do Kakele (~RGB 80..135, 16..55, 16..55)
        return r in 76..145 && g in 14..58 && b in 14..58 && (r - g) >= 42 && abs(g - b) <= 18
    }

    private fun isStoneFloor(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Piso de pedra cinza/bege de cidades, templos e masmorras
        return r in 85..185 && g in 85..185 && b in 85..185 && abs(r - g) <= 22 && abs(g - b) <= 22
    }

    private fun isCaveWall(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Parede marrom-escura de caverna (~RGB 50, 24, 3) ou preto sólido
        return r <= 76 && g <= 46 && b <= 18
    }

    private fun isRedRoofOrWall(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Apenas telhados vermelho-vivo externos (não confunde com piso bordô de caverna!)
        return r >= 158 && g <= 52 && b <= 52 && (r - g) >= 105
    }

    private fun isTreeShadowOrDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r < 55 && g < 102 && b < 45
    }

    private fun isWater(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b > 140 && b > r + 40 && b > g + 15
    }

    private fun isValidGround(pixel: Int): Boolean =
        isBrownGround(pixel) || isGreenGrass(pixel) || isRedCaveFloor(pixel) || isStoneFloor(pixel)

    private fun isCleanWalkableTile(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        preferBrown: Boolean = false
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val checks = arrayOf(
            intArrayOf(0, 0),
            intArrayOf(-14, 0),
            intArrayOf(14, 0),
            intArrayOf(0, -14),
            intArrayOf(0, 14),
            intArrayOf(-24, -24),
            intArrayOf(24, -24),
            intArrayOf(-24, 24),
            intArrayOf(24, 24)
        )
        var validCount = 0
        var brownCount = 0
        for (c in checks) {
            val px = (x + c[0]).coerceIn(0, w - 1)
            val py = (y + c[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isWoodenFence(p) || isCaveWall(p) || isRedRoofOrWall(p) || isPigPink(p) || isWater(p) || isTargetRed(p) || isTreeShadowOrDark(p)) {
                return false
            }
            if (isValidGround(p)) validCount++
            if (isBrownGround(p)) brownCount++
        }
        return if (preferBrown) brownCount >= 6 else validCount >= 5
    }

    // =========================================================================
    // v106: PESCA AUTOMÁTICA (detecção dinâmica do modal + rastreio do peixe por diferença multi-frame)
    // =========================================================================
    private data class FishBox(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /**
     * Detecta dinamicamente a janela "Pesca" em qualquer proporção de tela (16:9, 20:9, Poco X7 Pro, etc.)
     * localizando o botão vermelho 'X' no canto superior direito do modal e confirmando o azul do aquário.
     */
    private fun detectFishingModalBox(frame: Bitmap): FishBox? {
        val w = frame.width
        val h = frame.height
        if (w < 400 || h < 240) return null

        val sx0 = (w * 0.57f).toInt().coerceIn(0, w - 1)
        val sx1 = (w * 0.78f).toInt().coerceIn(sx0 + 1, w)
        val sy0 = (h * 0.14f).toInt().coerceIn(0, h - 1)
        val sy1 = (h * 0.34f).toInt().coerceIn(sy0 + 1, h)
        val step = (h / 180).coerceAtLeast(2)

        // Grade 10x10 sobre a área de busca para isolar o bloco compacto do botão vermelho 'X'
        val gCols = 10
        val gRows = 10
        val gCount = IntArray(gCols * gRows)
        val spanX = (sx1 - sx0).coerceAtLeast(1)
        val spanY = (sy1 - sy0).coerceAtLeast(1)

        var y = sy0
        while (y < sy1) {
            var x = sx0
            while (x < sx1) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r >= 155 && g <= 75 && b <= 75) {
                    val cx = ((x - sx0) * gCols / spanX).coerceIn(0, gCols - 1)
                    val cy = ((y - sy0) * gRows / spanY).coerceIn(0, gRows - 1)
                    val idx = cy * gCols + cx
                    gCount[idx] = gCount[idx] + 1
                }
                x += step
            }
            y += step
        }

        var bestScore = 0
        var bestCx = -1
        var bestCy = -1
        for (cy in 0 until gRows) {
            for (cx in 0 until gCols) {
                var sc = gCount[cy * gCols + cx]
                if (cx + 1 < gCols) sc += gCount[cy * gCols + (cx + 1)]
                if (cy + 1 < gRows) sc += gCount[(cy + 1) * gCols + cx]
                if (cx + 1 < gCols && cy + 1 < gRows) sc += gCount[(cy + 1) * gCols + (cx + 1)]
                if (sc > bestScore) {
                    bestScore = sc
                    bestCx = cx
                    bestCy = cy
                }
            }
        }
        if (bestScore < 6 || bestCx < 0) return null

        // Refina as bordas direita e inferior exatas do botão 'X' ao redor do pico vermelho
        val peakX = sx0 + ((bestCx + 1) * spanX) / gCols
        val peakY = sy0 + ((bestCy + 1) * spanY) / gRows
        val rad = (h * 0.045f).toInt().coerceAtLeast(12)
        val rx0 = (peakX - rad).coerceIn(sx0, sx1 - 1)
        val rx1 = (peakX + rad).coerceIn(rx0 + 1, sx1)
        val ry0 = (peakY - rad).coerceIn(sy0, sy1 - 1)
        val ry1 = (peakY + rad).coerceIn(ry0 + 1, sy1)

        var rxMax = -1
        var ryMax = -1
        var redHits = 0
        var yy = ry0
        while (yy < ry1) {
            var xx = rx0
            while (xx < rx1) {
                val p = frame.getPixel(xx, yy)
                if (Color.red(p) >= 155 && Color.green(p) <= 75 && Color.blue(p) <= 75) {
                    if (xx > rxMax) rxMax = xx
                    if (yy > ryMax) ryMax = yy
                    redHits++
                }
                xx += step
            }
            yy += step
        }
        if (redHits < 6 || rxMax <= w / 2) return null

        val halfW = rxMax - (w / 2)
        if (halfW < (h * 0.20f).toInt() || halfW > (w * 0.36f).toInt()) return null

        val ax0 = ((w / 2) - halfW).coerceIn(0, w - 2)
        val ax1 = ((w / 2) + halfW).coerceIn(ax0 + 20, w - 1)
        val ay0 = (ryMax + (h * 0.032f).toInt()).coerceIn(0, h - 20)
        val ay1 = (ay0 + (h * 0.445f).toInt()).coerceIn(ay0 + 20, h - 1)

        // Confirma o azul da água na metade superior do aquário
        val bx0 = ax0 + ((ax1 - ax0) * 0.15f).toInt()
        val bx1 = ax0 + ((ax1 - ax0) * 0.85f).toInt()
        val by0 = ay0 + ((ay1 - ay0) * 0.12f).toInt()
        val by1 = ay0 + ((ay1 - ay0) * 0.55f).toInt()
        val bStep = ((ax1 - ax0) / 14).coerceAtLeast(6)
        var blueHits = 0
        var total = 0
        var by = by0
        while (by < by1) {
            var bx = bx0
            while (bx < bx1) {
                val p = frame.getPixel(bx, by)
                val bVal = Color.blue(p)
                if (bVal > Color.red(p) + 20 && bVal >= 100) blueHits++
                total++
                bx += bStep
            }
            by += bStep
        }
        if (total <= 0 || (blueHits.toFloat() / total.toFloat()) < 0.35f) return null

        return FishBox(ax0, ay0, ax1, ay1)
    }

    /**
     * v110: Rastreio de pesca com fundo persistente por pixel (4 slots de cor):
     * - O fundo limpo NUNCA expira enquanto a minhoca fica em cima do peixe por vários segundos!
     * - Aprende permanentemente todas as fases das algas animadas (count >= 2).
     * - Varredura fina (passo ~2px) para o círculo branco da minhoca -> nunca perde o anel perto das bordas!
     */
    private fun trackSwimmingFish(frame: Bitmap, box: FishBox, now: Long): PointF? {
        val gw = fishGw
        val gh = fishGh
        val totalCells = gw * gh
        val slots = fishBgSlots
        val curr = IntArray(totalCells)

        val spanX = (box.right - box.left).coerceAtLeast(1)
        val spanY = (box.bottom - box.top).coerceAtLeast(1)

        // 1) Varredura fina (~2px) dedicada para localizar o círculo tracejado branco da minhoca com precisão
        val fineStep = (spanX / 130).coerceAtLeast(2)
        var whiteSumX = 0f
        var whiteSumY = 0f
        var whiteCnt = 0
        var fyScan = box.top
        while (fyScan < box.bottom) {
            var fxScan = box.left
            while (fxScan < box.right) {
                val p = frame.getPixel(fxScan, fyScan)
                if (Color.red(p) >= 215 && Color.green(p) >= 215 && Color.blue(p) >= 215) {
                    whiteSumX += fxScan.toFloat()
                    whiteSumY += fyScan.toFloat()
                    whiteCnt++
                }
                fxScan += fineStep
            }
            fyScan += fineStep
        }

        val wormGx = if (whiteCnt >= 6) {
            ((whiteSumX / whiteCnt.toFloat() - box.left.toFloat()) / spanX.toFloat()) * (gw - 1).toFloat()
        } else {
            -1f
        }
        val wormGy = if (whiteCnt >= 6) {
            ((whiteSumY / whiteCnt.toFloat() - box.top.toFloat()) / spanY.toFloat()) * (gh - 1).toFloat()
        } else {
            -1f
        }

        // 2) Amostra grade 66x42 do aquário inteiro (até o topo da barra verde)
        for (gy in 0 until gh) {
            val py = box.top + (gy * (spanY - 1)) / (gh - 1)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val px = box.left + (gx * (spanX - 1)) / (gw - 1)
                curr[rowOff + gx] = frame.getPixel(px, py)
            }
        }

        fishModalFrames++
        val minHitsReq = if (fishModalFrames >= 6) 2 else 1
        val scores = FloatArray(totalCells)

        // 3) Pontua cada célula contra os 4 slots persistentes de fundo (se já houver pelo menos 1 frame aprendido)
        if (fishModalFrames >= 2) {
            for (gy in 0 until gh) {
                val rowOff = gy * gw
                val yUp = (gy - 2).coerceAtLeast(0) * gw
                val yDn = (gy + 2).coerceAtMost(gh - 1) * gw
                for (gx in 0 until gw) {
                    val idx = rowOff + gx
                    val p = curr[idx]
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)

                    // Ignora folhagem verde animada das algas nos cantos
                    if (g > r + 15 && g > b + 6) continue

                    // v112: Mascara o anel tracejado branco, a minhoca rosa E o contorno escuro da minhoca
                    // (evita que a minhoca fique perseguindo a própria sombra na água!)
                    if (wormGx >= 0f) {
                        val distW = hypot((gx.toFloat() - wormGx).toDouble(), (gy.toFloat() - wormGy).toDouble()).toFloat()
                        if (distW <= 10.5f) {
                            val isWhiteRing = (r >= 180 && g >= 180 && b >= 180) ||
                                (distW >= 4.2f && r >= 145 && g >= 150 && b >= 150 && abs(r - b) <= 45)
                            val isWormBody = (distW <= 4.2f && (r > b + 6 || (r <= 85 && g <= 85 && b <= 95)))
                            if (isWhiteRing || isWormBody) continue
                        }
                    }

                    // Contraste local com 4 vizinhos a 2 células: elimina água vazia deixada para trás
                    val xLt = (gx - 2).coerceAtLeast(0)
                    val xRt = (gx + 2).coerceAtMost(gw - 1)
                    val pU = curr[yUp + gx]
                    val pD = curr[yDn + gx]
                    val pL = curr[rowOff + xLt]
                    val pR = curr[rowOff + xRt]
                    val nbR = (Color.red(pU) + Color.red(pD) + Color.red(pL) + Color.red(pR)) / 4
                    val nbG = (Color.green(pU) + Color.green(pD) + Color.green(pL) + Color.green(pR)) / 4
                    val nbB = (Color.blue(pU) + Color.blue(pD) + Color.blue(pL) + Color.blue(pR)) / 4
                    val localContrast = abs(r - nbR) + abs(g - nbG) + abs(b - nbB)
                    if (localContrast <= 26) continue

                    // v112: Só pontua contra slots CONFIRMADOS (hits >= minHitsReq), evitando falso positivo de 1 frame
                    val ns = fishBgN[idx]
                    val base = idx * slots
                    var minDiff = 9999
                    var hasRef = false
                    for (s in 0 until ns) {
                        if (fishBgHits[base + s] < minHitsReq) continue
                        hasRef = true
                        val d = abs(r - fishBgR[base + s]) + abs(g - fishBgG[base + s]) + abs(b - fishBgB[base + s])
                        if (d < minDiff) minDiff = d
                    }

                    if (hasRef && minDiff > 48) {
                        // Suaviza cantos inferiores das algas animadas (ainda permite pegar peixe lá se for forte)
                        val isSeaweedCorner = (gy >= gh * 0.58f) && (gx <= gw * 0.22f || gx >= gw * 0.78f)
                        scores[idx] = if (isSeaweedCorner) minDiff.toFloat() * 0.55f else minDiff.toFloat()
                    }
                }
            }
        }

        // 4) Encontra janela 5x5 mais forte (bônus suave de 1.20x perto da última posição do peixe)
        val hasRecentFish = lastFishGridX >= 0f && (now - lastFishSeenTime) < 1000L
        var bestVal = 0f
        var bestGx = -1
        var bestGy = -1
        if (fishModalFrames >= 2) {
            for (cy in 2 until (gh - 2)) {
                for (cx in 2 until (gw - 2)) {
                    var sum = 0f
                    for (dy in -2..2) {
                        val ro = (cy + dy) * gw
                        for (dx in -2..2) {
                            sum += scores[ro + (cx + dx)]
                        }
                    }
                    if (sum > 0f && hasRecentFish) {
                        val distPrev = hypot((cx.toFloat() - lastFishGridX).toDouble(), (cy.toFloat() - lastFishGridY).toDouble()).toFloat()
                        if (distPrev <= 14.0f) {
                            sum *= 1.15f
                        }
                    }
                    if (sum > bestVal) {
                        bestVal = sum
                        bestGx = cx
                        bestGy = cy
                    }
                }
            }
        }

        val detectedOk = bestVal >= 175f && bestGx >= 0

        // 5) Atualiza o fundo persistente APENAS fora da minhoca (raio > 11) e fora do peixe detectado (raio > 7)
        for (gy in 0 until gh) {
            val rowOff = gy * gw
            val wyDiff = if (wormGx >= 0f) gy.toFloat() - wormGy else 999f
            val wy2 = wyDiff * wyDiff
            val fyDiff = if (detectedOk) (gy - bestGy).toFloat() else 999f
            val fy2 = fyDiff * fyDiff
            for (gx in 0 until gw) {
                val idxCheck = rowOff + gx
                val pCheck = curr[idxCheck]
                val rC = Color.red(pCheck)
                val gC = Color.green(pCheck)
                val bC = Color.blue(pCheck)
                if (wormGx >= 0f) {
                    val wxDiff = gx.toFloat() - wormGx
                    val d2 = wxDiff * wxDiff + wy2
                    // Só pula aprendizado nos pixels do anel branco / minhoca, mantendo o aprendizado das algas ao redor!
                    if (d2 <= 110.0f) {
                        val isRingOrWorm = (rC >= 165 && gC >= 165 && bC >= 165) || (d2 <= 25.0f && rC > bC + 8)
                        if (isRingOrWorm) continue
                    }
                }
                if (detectedOk) {
                    val fxDiff = (gx - bestGx).toFloat()
                    if (fxDiff * fxDiff + fy2 <= 49.0f) continue
                }
                val idx = rowOff + gx
                val p = curr[idx]
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val ns = fishBgN[idx]
                val base = idx * slots
                var matched = -1
                for (s in 0 until ns) {
                    val d = abs(r - fishBgR[base + s]) + abs(g - fishBgG[base + s]) + abs(b - fishBgB[base + s])
                    if (d <= 34) {
                        matched = s
                        break
                    }
                }
                if (matched >= 0) {
                    val hCur = fishBgHits[base + matched]
                    if (hCur < 200) fishBgHits[base + matched] = hCur + 1
                } else if (ns < slots) {
                    fishBgR[base + ns] = r
                    fishBgG[base + ns] = g
                    fishBgB[base + ns] = b
                    fishBgHits[base + ns] = 1
                    fishBgN[idx] = ns + 1
                } else {
                    var minS = 0
                    var minH = fishBgHits[base]
                    for (s in 1 until slots) {
                        val hs = fishBgHits[base + s]
                        if (hs < minH) {
                            minH = hs
                            minS = s
                        }
                    }
                    if (minH <= 2) {
                        fishBgR[base + minS] = r
                        fishBgG[base + minS] = g
                        fishBgB[base + minS] = b
                        fishBgHits[base + minS] = 1
                    }
                }
            }
        }

        if (!detectedOk) return null

        // 6) Centroide ponderado 7x7 ao redor do pico para mirar no centro exato do peixe
        val ya = (bestGy - 3).coerceAtLeast(0)
        val yb = (bestGy + 3).coerceAtMost(gh - 1)
        val xa = (bestGx - 3).coerceAtLeast(0)
        val xb = (bestGx + 3).coerceAtMost(gw - 1)
        var wSum = 0f
        var wxSum = 0f
        var wySum = 0f
        for (yy in ya..yb) {
            val ro = yy * gw
            for (xx in xa..xb) {
                val sc = scores[ro + xx]
                if (sc > 0f) {
                    wSum += sc
                    wxSum += xx.toFloat() * sc
                    wySum += yy.toFloat() * sc
                }
            }
        }
        if (wSum <= 0f) return null

        val cgx = wxSum / wSum
        val cgy = wySum / wSum
        lastFishGridX = cgx
        lastFishGridY = cgy
        val fx = box.left.toFloat() + (cgx / (gw - 1).toFloat()) * spanX.toFloat()
        val fy = box.top.toFloat() + (cgy / (gh - 1).toFloat()) * spanY.toFloat()
        return PointF(fx, fy)
    }

    private fun handleFishingStep(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height
        val box = detectFishingModalBox(frame)
        if (box != null) {
            isFishingModalActive = true
            // Só reseta o fundo memorizado se a janela mudou de posição/tamanho (NUNCA reseta entre peixes!)
            if (lastFishBoxLeft >= 0 && (abs(box.left - lastFishBoxLeft) > 8 || abs(box.top - lastFishBoxTop) > 8)) {
                resetFishBgModel()
            }
            lastFishBoxLeft = box.left
            lastFishBoxTop = box.top

            val detected = trackSwimmingFish(frame, box, now)
            var clickX = -1f
            var clickY = -1f

            if (detected != null) {
                // v112: Antecipação moderada (20%) para manter a minhoca em cima do peixe sem passar dele nas curvas!
                if (lastFishTargetX > 0f && now - lastFishSeenTime < 900L) {
                    val vx = (detected.x - lastFishTargetX).coerceIn(-55f, 55f)
                    val vy = (detected.y - lastFishTargetY).coerceIn(-55f, 55f)
                    clickX = (detected.x + vx * 0.20f).coerceIn((box.left + 8).toFloat(), (box.right - 8).toFloat())
                    clickY = (detected.y + vy * 0.20f).coerceIn((box.top + 8).toFloat(), (box.bottom - 8).toFloat())
                } else {
                    clickX = detected.x
                    clickY = detected.y
                }
                lastFishTargetX = detected.x
                lastFishTargetY = detected.y
                lastFishSeenTime = now
            } else if (lastFishTargetX > 0f && now - lastFishSeenTime < 1400L) {
                clickX = lastFishTargetX
                clickY = lastFishTargetY
            }

            if (clickX > 0f && now - lastFishDragTime >= 80L) {
                lastFishDragTime = now
                onTap(clickX, clickY, 30L)
                onStatusChanged("🎣 Peixe (${clickX.toInt()},${clickY.toInt()})")
            } else if (fishModalFrames < 2) {
                onStatusChanged("🎣 Calibrando aquário...")
            }
            return true
        } else {
            isFishingModalActive = false
            // Mantém o modelo persistente de 4 slots aprendido para o próximo peixe começar em 0ms!
            lastFishTargetX = -1f
            lastFishTargetY = -1f
            lastFishGridX = -1f
            lastFishGridY = -1f
            lastFishSeenTime = 0L
            if (now - lastFishCastTime >= 750L) {
                lastFishCastTime = now
                val wx = if (fishingWaterPoint.x > 0f) fishingWaterPoint.x else (w * 0.24f)
                val wy = if (fishingWaterPoint.y > 0f) fishingWaterPoint.y else (h * 0.45f)
                onTap(wx, wy, 45L)
                onStatusChanged("🎣 Jogando isca na água...")
            }
            return true
        }
    }
}
