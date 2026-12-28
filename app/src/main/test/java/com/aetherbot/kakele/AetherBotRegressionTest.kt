package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Suíte Automática de Regressão do AetherBot (Kakele Online).
 *
 * Roda no GitHub Actions ANTES de gerar o APK (./gradlew testDebugUnitTest).
 * Se qualquer alteração futura quebrar um bug já corrigido, o build falha
 * imediatamente indicando qual comportamento regrediu.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AetherBotRegressionTest {

    private lateinit var engine: BestiaryEngine

    @Before
    fun setUp() {
        engine = BestiaryEngine(
            onTap = { _, _, _ -> },
            onKillCountUpdated = { _, _ -> },
            onGoalReached = {},
            onStatusChanged = {}
        )
    }

    private fun newFrame(w: Int = 800, h: Int = 360, bgColor: Int = Color.rgb(64, 114, 40)): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(bgColor)
        return bmp
    }

    private fun fillRect(bmp: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
        val c = Canvas(bmp)
        val p = Paint().apply {
            this.color = color
            style = Paint.Style.FILL
        }
        c.drawRect(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat(), p)
    }

    private fun drawMobHpBar(
        bmp: Bitmap,
        cx: Int,
        cy: Int,
        widthPx: Int = 22,
        heightPx: Int = 3,
        fillColor: Int = Color.rgb(41, 198, 66),
        fillRatio: Float = 1.0f
    ) {
        val left = cx - widthPx / 2
        val right = left + widthPx
        val top = cy - heightPx / 2
        val bot = top + heightPx
        // Moldura preta (1px acima e abaixo + fundo vazio escuro)
        fillRect(bmp, left - 1, top - 1, right + 1, bot + 1, Color.rgb(15, 15, 15))
        val filledRight = left + (widthPx * fillRatio).toInt().coerceAtLeast(1)
        fillRect(bmp, left, top, filledRight, bot, fillColor)
    }

    // -------------------------------------------------------------------------
    // 1. POÇÃO DE MANA & BARRAS DE HP/MP (Bug v124)
    // -------------------------------------------------------------------------

    @Test
    fun test01_emptyMpBarReturns1PercentInsteadOfMinusOne() {
        val bmp = newFrame(800, 360)
        // Desenha barra de Mana 0% (escura/vazia RGB 19,19,19) na posição real do Kakele
        fillRect(bmp, (800 * 0.115f).toInt(), (360 * 0.058f).toInt(), (800 * 0.262f).toInt(), (360 * 0.098f).toInt(), Color.rgb(19, 19, 19))
        val mpPct = engine.readBarPercent(bmp, isHp = false)
        assertEquals("Barra de Mana 0% deve retornar 1% para disparar Poção MP!", 1, mpPct)
        bmp.recycle()
    }

    @Test
    fun test02_hpFullAndMpHalfReadAccurately() {
        val bmp = newFrame(800, 360)
        val x0 = (800 * 0.116f).toInt()
        val x1 = (800 * 0.262f).toInt()
        val xMid = (x0 + x1) / 2
        // HP 100% verde
        fillRect(bmp, x0, (360 * 0.012f).toInt(), x1, (360 * 0.048f).toInt(), Color.rgb(45, 175, 55))
        // MP 50% azul + 50% vazio escuro
        fillRect(bmp, x0, (360 * 0.060f).toInt(), xMid, (360 * 0.096f).toInt(), Color.rgb(55, 118, 223))
        fillRect(bmp, xMid, (360 * 0.060f).toInt(), x1, (360 * 0.096f).toInt(), Color.rgb(19, 19, 19))

        val hp = engine.readBarPercent(bmp, isHp = true)
        val mp = engine.readBarPercent(bmp, isHp = false)
        assertTrue("HP cheio esperado >= 95%, veio $hp%", hp >= 95)
        assertTrue("MP metade esperado entre 42% e 58%, veio $mp%", mp in 42..58)
        bmp.recycle()
    }

    // -------------------------------------------------------------------------
    // 2. BONEQUINHO DE PERSEGUIR & SOBREPOSIÇÃO COM HUR (Bugs v129/v130)
    // -------------------------------------------------------------------------

    @Test
    fun test03_chaseStickmanDetectsRedGrayBlueAndHidden() {
        val w = 800
        val h = 360
        val cx = (w * 0.916f).toInt()
        val cy = (h * 0.935f).toInt()

        // HIDDEN (apenas grama sem contorno preto)
        val bmpHidden = newFrame(w, h)
        assertEquals(BestiaryEngine.ChaseState.HIDDEN, engine.detectChaseButtonState(bmpHidden))
        bmpHidden.recycle()

        // RED (vermelho coral real do Kakele RGB 213,90,95 + contorno preto)
        val bmpRed = newFrame(w, h)
        fillRect(bmpRed, cx - 12, cy - 12, cx + 12, cy + 12, Color.rgb(12, 12, 12))
        fillRect(bmpRed, cx - 9, cy - 9, cx + 9, cy + 9, Color.rgb(213, 90, 95))
        assertEquals(BestiaryEngine.ChaseState.RED, engine.detectChaseButtonState(bmpRed))
        bmpRed.recycle()

        // GRAY (neutro/parado RGB 130,130,130 + contorno preto)
        val bmpGray = newFrame(w, h)
        fillRect(bmpGray, cx - 12, cy - 12, cx + 12, cy + 12, Color.rgb(12, 12, 12))
        fillRect(bmpGray, cx - 9, cy - 9, cx + 9, cy + 9, Color.rgb(130, 130, 130))
        assertEquals(BestiaryEngine.ChaseState.GRAY, engine.detectChaseButtonState(bmpGray))
        bmpGray.recycle()

        // BLUE (follow RGB 50,115,215 + contorno preto)
        val bmpBlue = newFrame(w, h)
        fillRect(bmpBlue, cx - 12, cy - 12, cx + 12, cy + 12, Color.rgb(12, 12, 12))
        fillRect(bmpBlue, cx - 9, cy - 9, cx + 9, cy + 9, Color.rgb(50, 115, 215))
        assertEquals(BestiaryEngine.ChaseState.BLUE, engine.detectChaseButtonState(bmpBlue))
        bmpBlue.recycle()
    }

    @Test
    fun test04_safeHurTapPointShiftsAwayWhenChaseStickmanVisible() {
        val w = 800
        val h = 360
        val bmp = newFrame(w, h)
        val cx = (w * 0.916f).toInt()
        val cy = (h * 0.935f).toInt()
        fillRect(bmp, cx - 12, cy - 12, cx + 12, cy + 12, Color.rgb(12, 12, 12))
        fillRect(bmp, cx - 9, cy - 9, cx + 9, cy + 9, Color.rgb(213, 90, 95))

        val overlappingHur = PointF(w * 0.910f, h * 0.920f)
        val safePt = engine.safeHurTapPoint(bmp, overlappingHur)
        assertTrue("Hur sobreposto ao bonequinho deve deslocar X <= 0.89*W", safePt.x <= w * 0.89f)
        assertTrue("Hur sobreposto ao bonequinho deve deslocar Y <= 0.86*H", safePt.y <= h * 0.86f)
        bmp.recycle()
    }

    // -------------------------------------------------------------------------
    // 3. MIRA VERMELHA OCA & BARRA DE ALVO SUPERIOR ESQUERDA (Bugs v130/v131)
    // -------------------------------------------------------------------------

    @Test
    fun test05_hollowTargetBoxDetectedAndSolidRedCarpetRejected() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f
        val half = (ts * 0.48f).toInt()
        val targetColor = Color.rgb(155, 42, 26) // vermelho real da mira do Kakele

        // Quadrado OCO real em volta de um mob em (520, 210)
        val bmpReal = newFrame(w, h)
        val cx = 520
        val cy = 210
        fillRect(bmpReal, cx - half, cy - half, cx + half, cy - half + 2, targetColor) // topo
        fillRect(bmpReal, cx - half, cy + half - 2, cx + half, cy + half, targetColor) // base
        fillRect(bmpReal, cx - half, cy - half, cx - half + 2, cy + half, targetColor) // esq
        fillRect(bmpReal, cx + half - 2, cy - half, cx + half, cy + half, targetColor) // dir
        assertTrue("Quadrado oco real da mira deve ser detectado!", engine.hasTrueRedTargetBox(bmpReal, cx, cy, ts))
        assertNotNull("findAnyLockedTarget deve achar o alvo travado!", engine.findAnyLockedTarget(bmpReal, w * 0.5f, h * 0.5f, ts))
        bmpReal.recycle()

        // Tapete/bandeira VERMELHO SÓLIDO (não é oco!) deve ser REJEITADO
        val bmpSolid = newFrame(w, h)
        fillRect(bmpSolid, cx - half, cy - half, cx + half, cy + half, targetColor)
        assertFalse("Tapete/bandeira vermelho sólido NÃO pode ser confundido com mira!", engine.hasTrueRedTargetBox(bmpSolid, cx, cy, ts))
        bmpSolid.recycle()
    }

    @Test
    fun test06_topLeftTargetHudRequiresMetallicFrameAndRedName() {
        val w = 800
        val h = 360
        // 1) Fundo comum com poucos pixels vermelhos (flor/telhado) -> FALSE
        val bmpFalse = newFrame(w, h)
        fillRect(bmpFalse, (w * 0.14f).toInt(), (h * 0.21f).toInt(), (w * 0.15f).toInt(), (h * 0.22f).toInt(), Color.rgb(180, 30, 30))
        assertFalse("Telhado/flor no canto superior esquerdo NÃO pode fingir alvo travado!", engine.hasTopLeftTargetHud(bmpFalse))
        bmpFalse.recycle()

        // 2) Barra real de alvo no canto superior esquerdo (moldura metálica + fundo verde + nome vermelho) -> TRUE
        val bmpTrue = newFrame(w, h)
        val x0 = (w * 0.114f).toInt()
        val x1 = (w * 0.205f).toInt()
        val y0 = (h * 0.192f).toInt()
        val y1 = (h * 0.242f).toInt()
        fillRect(bmpTrue, x0, y0, x1, y1, Color.rgb(55, 58, 65)) // moldura metálica
        fillRect(bmpTrue, x0 + 2, y0 + 2, x1 - 2, y1 - 2, Color.rgb(42, 130, 50)) // HP verde
        fillRect(bmpTrue, x0 + 18, y0 + 5, x1 - 18, y1 - 5, Color.rgb(195, 35, 35)) // nome vermelho
        assertTrue("Barra de alvo real no canto superior esquerdo deve retornar TRUE!", engine.hasTopLeftTargetHud(bmpTrue))
        bmpTrue.recycle()
    }

    // -------------------------------------------------------------------------
    // 4. DETECÇÃO DE 1 MOB TRANSLÚCIDO, GRAMA, GIRASSÓIS E ENFURECER (v120..v131)
    // -------------------------------------------------------------------------

    @Test
    fun test07_translucentFullHpMobDetectedAndBrightGrassRejected() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f

        // Apenas grama clara (RGB 78,158,54) -> NÃO pode detectar nenhum mob!
        val bmpGrass = newFrame(w, h, Color.rgb(78, 158, 54))
        assertNull("Grama clara NUNCA pode ser detectada como monstro!", engine.findNearestCreatureByHpBar(bmpGrass, w * 0.5f, h * 0.5f, ts))
        bmpGrass.recycle()

        // 1 único Nobre com barra verde TRANSLÚCIDA (RGB 58,102,66) + moldura preta -> DEVE detectar!
        val bmpMob = newFrame(w, h)
        drawMobHpBar(bmpMob, cx = (w * 0.5f + ts * 1.1f).toInt(), cy = (h * 0.5f - ts * 0.6f).toInt(), fillColor = Color.rgb(58, 102, 66))
        val found = engine.findNearestCreatureByHpBar(bmpMob, w * 0.5f, h * 0.5f, ts)
        assertNotNull("1 mob sozinho com barra verde translúcida (HP cheio) DEVE ser detectado!", found)
        bmpMob.recycle()
    }

    @Test
    fun test08_sunflowersNotCountedAsMobs() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f
        val bmp = newFrame(w, h)
        // Desenha 3 girassóis dourados (RGB 187,139,45) ao redor do personagem
        drawMobHpBar(bmp, cx = (w * 0.5f + ts).toInt(), cy = (h * 0.5f - ts * 0.5f).toInt(), fillColor = Color.rgb(187, 139, 45))
        drawMobHpBar(bmp, cx = (w * 0.5f - ts).toInt(), cy = (h * 0.5f - ts * 0.5f).toInt(), fillColor = Color.rgb(187, 139, 45))
        assertEquals("Girassóis NUNCA podem contar como mobs!", 0, engine.countNearbyMonstersByHpBar(bmp, w * 0.5f, h * 0.5f, ts))
        bmp.recycle()
    }

    @Test
    fun test09_singleMobWithBloodSplatterNotCountedAsTwoMobs() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f
        val bmp = newFrame(w, h)
        // 1 mob real colado à esquerda
        val mx = (w * 0.5f - ts * 1.0f).toInt()
        val my = (h * 0.5f - ts * 0.5f).toInt()
        drawMobHpBar(bmp, cx = mx, cy = my, fillColor = Color.rgb(41, 198, 66))
        // Manchas de sangue vermelho no chão ao redor (2D sem trilha escura de barra)
        fillRect(bmp, mx - 4, my + 24, mx + 5, my + 30, Color.rgb(215, 5, 5))
        fillRect(bmp, (w * 0.5f + ts * 0.9f).toInt(), (h * 0.5f).toInt(), (w * 0.5f + ts * 0.9f).toInt() + 8, (h * 0.5f).toInt() + 6, Color.rgb(220, 0, 0))

        val cnt = engine.countNearbyMonstersByHpBar(bmp, w * 0.5f, h * 0.5f, ts)
        assertTrue("1 mob + sangue no chão não pode contar >= 2 (veio $cnt)!", cnt <= 1)
        bmp.recycle()
    }

    @Test
    fun test10_twoMeleeMobsCountedAndFarMobsIgnored() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f

        // 2 mobs LONGE (a 2.5 tiles à esquerda) -> NÃO devem disparar Enfurecer Peq.!
        val bmpFar = newFrame(w, h)
        drawMobHpBar(bmpFar, cx = (w * 0.5f - ts * 2.5f).toInt(), cy = (h * 0.5f - ts * 0.6f).toInt())
        drawMobHpBar(bmpFar, cx = (w * 0.5f - ts * 2.5f).toInt(), cy = (h * 0.5f + ts * 0.3f).toInt())
        assertEquals("Mobs a 2.5 tiles NÃO podem contar como colados!", 0, engine.countNearbyMonstersByHpBar(bmpFar, w * 0.5f, h * 0.5f, ts))
        bmpFar.recycle()

        // 2 mobs COLADOS (1 tile à esquerda e 1 tile à direita) -> DEVE contar 2!
        val bmpClose = newFrame(w, h)
        drawMobHpBar(bmpClose, cx = (w * 0.5f - ts * 1.0f).toInt(), cy = (h * 0.5f - ts * 0.7f).toInt())
        drawMobHpBar(bmpClose, cx = (w * 0.5f + ts * 1.0f).toInt(), cy = (h * 0.5f - ts * 0.7f).toInt())
        assertEquals("2 mobs colados DEVEM contar 2!", 2, engine.countNearbyMonstersByHpBar(bmpClose, w * 0.5f, h * 0.5f, ts))
        bmpClose.recycle()
    }

    @Test
    fun test11_kakeleOptionsModalPausesMobSpellCount() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f
        val bmp = newFrame(w, h)
        // 2 mobs colados, mas janela "Opções" (botões azuis grandes no centro) está aberta
        drawMobHpBar(bmp, cx = (w * 0.5f - ts * 1.0f).toInt(), cy = (h * 0.5f - ts * 0.7f).toInt())
        drawMobHpBar(bmp, cx = (w * 0.5f + ts * 1.0f).toInt(), cy = (h * 0.5f - ts * 0.7f).toInt())
        fillRect(bmp, (w * 0.42f).toInt(), (h * 0.35f).toInt(), (w * 0.58f).toInt(), (h * 0.52f).toInt(), Color.rgb(30, 120, 220))
        assertTrue(engine.isKakeleOptionsModalOpen(bmp))
        assertEquals("Menu Opções aberto deve zerar contagem de mobs!", 0, engine.countNearbyMonstersByHpBar(bmp, w * 0.5f, h * 0.5f, ts))
        bmp.recycle()
    }

    @Test
    fun test12_purpleSpellCooldownCurtainDetection() {
        val w = 800
        val h = 360
        val pt = PointF(w * 0.897f, h * 0.690f)
        val cx = pt.x.toInt()
        val cy = pt.y.toInt()

        // Pronta: topo e base igualmente iluminados com ícone roxo
        val bmpReady = newFrame(w, h)
        fillRect(bmpReady, cx - 18, cy - 20, cx + 18, cy + 20, Color.rgb(125, 35, 145))
        assertTrue("Magia roxa sem cortina escura deve estar PRONTA!", engine.isPurpleSpellReady(bmpReady, pt))
        bmpReady.recycle()

        // Em recarga: parte superior clara, parte inferior escurecida pela cortina
        val bmpCd = newFrame(w, h)
        fillRect(bmpCd, cx - 18, cy - 20, cx + 18, cy, Color.rgb(125, 35, 145))
        fillRect(bmpCd, cx - 18, cy, cx + 18, cy + 20, Color.rgb(65, 18, 75))
        assertFalse("Magia roxa com cortina escura embaixo NÃO pode estar pronta!", engine.isPurpleSpellReady(bmpCd, pt))
        bmpCd.recycle()
    }

    // -------------------------------------------------------------------------
    // 5. IGNORAR CRIATURAS, PRIORIDADE DE BUFFS, PAREDES E OCR (v124..v130)
    // -------------------------------------------------------------------------

    @Test
    fun test13_ignoreCreatureListMatchesFuzzyAndAccents() {
        engine.setIgnoredCreatureNamesRaw("Porco, Pombo")
        assertTrue(engine.isCreatureNameIgnored("Porco"))
        assertTrue(engine.isCreatureNameIgnored("P0rco"))
        assertTrue(engine.isCreatureNameIgnored("Pombo"))
        assertTrue(engine.isCreatureNameIgnored("Pomb0"))
        assertFalse(engine.isCreatureNameIgnored("Nobre"))
        assertFalse(engine.isCreatureNameIgnored("Pirata"))
    }

    @Test
    fun test14_comboAndHurPriorityReportDueWhenEnabledAndCalibrated() {
        val now = 100_000L
        engine.comboAtkSpeedButton = PointF(600f, 300f)
        engine.setComboAtk(true)
        assertTrue("Combo Ataque recém-ligado deve sinalizar prioridade (isComboBuffDue)!", engine.isComboBuffDue(now))

        engine.hurButton = PointF(700f, 300f)
        engine.setAutoHur(true)
        assertTrue("Hur recém-ligado deve sinalizar prioridade (isHurDue)!", engine.isHurDue(now))
    }

    @Test
    fun test15_houseWallAndWaterBlockAutoAtkLineOfSight() {
        val w = 800
        val h = 360
        val ts = h * 0.0914f
        val bmp = newFrame(w, h)
        // Parede cinza-claro de casa entre o personagem (400, 180) e o mob (520, 180)
        fillRect(bmp, 445, 140, 475, 220, Color.rgb(172, 174, 178))
        assertTrue("Parede cinza de casa DEVE bloquear alvo no Auto Atk!", engine.hasFenceBetween(bmp, 400f, 180f, 520f, 180f, ts))
        bmp.recycle()

        // Água azul entre o personagem e o mob
        val bmpWater = newFrame(w, h)
        fillRect(bmpWater, 445, 140, 480, 220, Color.rgb(32, 90, 165))
        assertTrue("Água DEVE bloquear alvo no Auto Atk!", engine.hasFenceBetween(bmpWater, 400f, 180f, 520f, 180f, ts))
        bmpWater.recycle()
    }

    @Test
    fun test16_worldCoordParserHandlesKakeleFormats() {
        val c1 = engine.parseWorldCoordMlKit("106, 420, 0")
        assertNotNull(c1)
        assertEquals(106, c1!!.x)
        assertEquals(420, c1.y)
        assertEquals(0, c1.z)

        val c2 = engine.parseWorldCoordMlKit("144.393.0")
        assertNotNull(c2)
        assertEquals(144, c2!!.x)
        assertEquals(393, c2.y)
        assertEquals(0, c2.z)
    }

    // -------------------------------------------------------------------------
    // 6. MOVIMENTAÇÃO: TRILHA SQM-A-SQM + A* + HOLD CONTÍNUO + TELEMETRIA (v133)
    // -------------------------------------------------------------------------

    @Test
    fun test17_aStarNavigatesAroundWallAndCountsStraightRun() {
        val nav = RouteNavigator()
        nav.loadRouteBreadcrumbs(
            listOf(
                RouteNavigator.GridTile(100, 400, 0),
                RouteNavigator.GridTile(105, 400, 0),
                RouteNavigator.GridTile(105, 404, 0)
            )
        )
        val step = nav.computeStep(100, 400, 0, 105, 404, 0, nowMs = 1000L)
        assertNotNull("A* deve encontrar rota em L até o destino!", step)
        assertEquals("Primeiro passo deve seguir a reta para direita (R)", "R", step!!.dir)
        assertEquals("Reta limpa antes da esquina deve ter exatamente 5 SQMs!", 5, step.straightSqms)
        assertTrue("Passo deve estar em cima da trilha gravada!", step.onTrail)
    }

    @Test
    fun test18_aStarLearnsBlockedWallAndDetoursInsideCorridor() {
        val nav = RouteNavigator()
        nav.loadRouteBreadcrumbs(
            listOf(
                RouteNavigator.GridTile(135, 418, 0),
                RouteNavigator.GridTile(135, 421, 0),
                RouteNavigator.GridTile(128, 421, 0),
                RouteNavigator.GridTile(128, 418, 0)
            )
        )
        nav.markBlocked(134, 421, 0, nowMs = 1000L)
        val step = nav.computeStep(135, 421, 0, 128, 421, 0, nowMs = 1500L)
        assertNotNull(step)
        assertEquals("Com parede à esquerda no limite sul da rota, A* deve desviar p/ CIMA (U) e NUNCA p/ baixo!", "U", step!!.dir)
    }

    @Test
    fun test19_aStarReturnsToNearestBreadcrumbAfterCombatPull() {
        val nav = RouteNavigator()
        nav.loadRouteBreadcrumbs(
            listOf(
                RouteNavigator.GridTile(110, 400, 0),
                RouteNavigator.GridTile(120, 400, 0)
            )
        )
        assertEquals(3, nav.distanceToTrail(115, 403, 0))
        val step = nav.computeStep(115, 403, 0, 120, 400, 0, nowMs = 1000L)
        assertNotNull(step)
        assertEquals("Fora da trilha, A* deve priorizar voltar para a rua (U) antes de correr por fora!", "U", step!!.dir)
    }

    @Test
    fun test20_continuousHoldCalibratesHurAndNormalSpeedSeparately() {
        val nav = RouteNavigator()
        repeat(6) {
            nav.recordStrideSample(holdMs = 320L, sqmsMoved = 4, hurActive = true)
            nav.recordStrideSample(holdMs = 600L, sqmsMoved = 4, hurActive = false)
        }
        assertTrue("Hur deve calibrar mais rápido que Normal!", nav.msPerSqmHur < nav.msPerSqmNormal - 30f)

        val planHur = nav.computeContinuousHold(straightSqms = 5, hurActive = true, autoAtkEnabled = true, sameCoordHits = 0)
        val planNorm = nav.computeContinuousHold(straightSqms = 5, hurActive = false, autoAtkEnabled = true, sameCoordHits = 0)
        assertTrue("Hold de 5 SQMs com Hur deve ser menor que sem Hur!", planHur.holdMs < planNorm.holdMs)
        assertTrue("Hold contínuo de 5 SQMs deve ser firme (>= 280ms)!", planHur.holdMs >= 280L)
    }

    @Test
    fun test21_routeTelemetryExportsValidCsvAndSummary() {
        val nav = RouteNavigator()
        nav.resetTelemetry(10_000L)
        nav.recordTelemetry(10_000L, 110, 400, 0, 1, "R", 350L, 100f, 0, "A*trilha")
        nav.recordTelemetry(10_450L, 114, 400, 0, 2, "D", 100L, 100f, 1, "A*trilha")
        assertEquals(2, nav.telemetryCount())
        val csv = nav.exportTelemetryCsv()
        assertTrue(csv.contains("ms,x,y,z,wp,dir,hold_ms,ms_per_sqm,dev_trail,note"))
        assertTrue(csv.contains("0,110,400,0,1,R,350,100,0,A*trilha"))
        assertTrue(nav.telemetrySummary().contains("2 passos"))
    }

    // -------------------------------------------------------------------------
    // 7. PROTEÇÃO CONTRA CLIQUES NA JANELA "MAPA" ABERTA (Bug v133 -> Fix v134)
    // -------------------------------------------------------------------------

    @Test
    fun test22_openMapaWindowBlocksSwordAndSpellClicksUnderneath() {
        val now = 50_000L
        // Janela "Mapa" aberta no lado direito cobrindo a espada azul (0.818w, 0.637h em 800x360 = 654, 229)
        engine.setMapaBoundsForTest(left = 460f, top = 40f, right = 700f, bottom = 250f, seenAtMs = now)
        assertTrue("Espada azul sob o Mapa aberto DEVE ser bloqueada!", engine.isPointCoveredByOpenMapa(654f, 229f, now + 2000L))
        assertFalse("Botão fora da janela Mapa (ex.: Hur embaixo) deve continuar liberado!", engine.isPointCoveredByOpenMapa(560f, 320f, now + 2000L))
    }

    @Test
    fun test23_openMapaExclusionPersistsAcross8SecondCombatAndExpiresAfter12s() {
        val t0 = 100_000L
        engine.setMapaBoundsForTest(left = 460f, top = 40f, right = 700f, bottom = 250f, seenAtMs = t0)
        // Durante um combate de 8 segundos, a exclusão do Mapa NÃO pode expirar (antes expirava em 4s!)
        assertTrue("Exclusão do Mapa deve continuar ativa após 8s de combate!", engine.isPointCoveredByOpenMapa(600f, 150f, t0 + 8_000L))
        // Após 13s sem ver o Mapa (usuário fechou), volta a liberar
        assertFalse("Exclusão do Mapa deve expirar após 12s sem ver o Mapa!", engine.isPointCoveredByOpenMapa(600f, 150f, t0 + 13_000L))
    }

    @Test
    fun test24_detectChaseButtonStateHandlesDimmedRedAndGrayShades() {
        val bmp = Bitmap.createBitmap(800, 360, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(34, 92, 34))
        val cx = (800 * 0.916f).toInt()
        val cy = (360 * 0.935f).toInt()
        // Contorno preto + vermelho mais escuro (126, 78, 78) que falhava no filtro antigo (>=135, diff>=45)
        for (y in (cy - 14)..(cy + 14)) {
            for (x in (cx - 14)..(cx + 14)) {
                val border = (y <= cy - 11 || y >= cy + 11 || x <= cx - 11 || x >= cx + 11)
                bmp.setPixel(x, y, if (border) Color.rgb(18, 18, 18) else Color.rgb(126, 78, 78))
            }
        }
        assertEquals("Vermelho escuro do bonequinho DEVE ser detectado como RED!", BestiaryEngine.ChaseState.RED, engine.detectChaseButtonState(bmp))
    }

    // -------------------------------------------------------------------------
    // 8. VELOCIDADE REAL (SEM ZIGUE-ZAGUE) & AVANÇO PÓS-COMBATE (v137)
    // -------------------------------------------------------------------------

    @Test
    fun test25_aStarTurnPenaltyGroupsDiagonalIntoStraightRuns() {
        val nav = RouteNavigator()
        // Rota diagonal aberta de (100,400) até (105,405) — sem penalidade de curva, A* faz R,D,R,D (straight=1)
        val step = nav.computeStep(100, 400, 0, 105, 405, 0, nowMs = 1000L)
        assertNotNull(step)
        assertTrue("Com penalidade de curva, A* deve agrupar reta >= 4 SQMs em vez de 1 SQM por vez!", step!!.straightSqms >= 4)
    }

    @Test
    fun test26_continuousHoldHasMinimalTailGapForFastWalking() {
        val nav = RouteNavigator()
        val plan = nav.computeContinuousHold(straightSqms = 6, hurActive = true, autoAtkEnabled = true, sameCoordHits = 0)
        assertTrue("Hold contínuo de 6 SQMs deve ser longo (>= 450ms)!", plan.holdMs >= 450L)
        assertTrue("Pausa pós-hold em reta deve ser mínima (<= 25ms)!", (plan.waitMs - plan.holdMs) <= 25L)
    }

    // -------------------------------------------------------------------------
    // 9. POÇÃO DE MANA COM HUD MINIMIZADO AO LADO + RETA SEM ESCADINHA (v138)
    // -------------------------------------------------------------------------

    @Test
    fun test27_minimizedHudNextToVitalsDoesNotBlockManaPotion() {
        // HUD minimizado logo à direita da barra de HP/MP (x = 0.23w..0.52w) NÃO pode bloquear leitura!
        engine.setHudRect(left = 184f, top = 8f, right = 416f, bottom = 30f) // em 800x360: left=0.23w
        assertFalse("HUD minimizado ao lado do HP/MP (0.23w) NÃO deve bloquear Poção de Mana!", engine.isHudCoveringVitals(800, 360))
        // Mas se arrastar o HUD bem por cima da barra (x = 0.12w..0.40w), aí sim avisa
        engine.setHudRect(left = 96f, top = 8f, right = 320f, bottom = 30f)
        assertTrue("HUD em cima do HP/MP (0.12w) DEVE ser detectado!", engine.isHudCoveringVitals(800, 360))
    }

    @Test
    fun test28_aStarGroupsStraightRunEvenWithBresenhamDiagonalBreadcrumbs() {
        val nav = RouteNavigator()
        // Rota levemente diagonal (125,421) -> (116,422) que antes gerava escadinha (straightSqms = 1)!
        nav.loadRouteBreadcrumbs(
            listOf(
                RouteNavigator.GridTile(125, 421, 0),
                RouteNavigator.GridTile(116, 422, 0)
            )
        )
        val step = nav.computeStep(125, 421, 0, 116, 422, 0, nowMs = 1000L)
        assertNotNull(step)
        assertEquals("Deve ir para esquerda (L)", "L", step!!.dir)
        assertTrue("Reta longa com desnível de 1 SQM deve agrupar >= 5 SQMs (e nunca L x1)!", step.straightSqms >= 5)
    }

    @Test
    fun test29_potionButtonsKeepCalibratedPositionWithoutTemplateRelocation() {
        val bmp = newFrame(800, 360)
        val calibratedMp = PointF(310f, 320f)
        val calibratedHp = PointF(260f, 320f)
        engine.mpPotButton = calibratedMp
        engine.hpPotButton = calibratedHp
        // Mesmo com template diferente (contador mudou de 5133 para 5132), deve manter a posição exata!
        engine.setButtonTemplate("mpPotBtn", IntArray(144) { Color.rgb(255, 0, 255) })
        engine.setButtonTemplate("hpPotBtn", IntArray(144) { Color.rgb(255, 255, 0) })

        val resolvedMp = engine.resolveButtonPosition(bmp, "mpPotBtn", 10_000L)
        val resolvedHp = engine.resolveButtonPosition(bmp, "hpPotBtn", 10_000L)
        assertEquals(calibratedMp.x, resolvedMp.x, 0.01f)
        assertEquals(calibratedMp.y, resolvedMp.y, 0.01f)
        assertEquals(calibratedHp.x, resolvedHp.x, 0.01f)
        assertEquals(calibratedHp.y, resolvedHp.y, 0.01f)
        bmp.recycle()
    }

    @Test
    fun test30_openCvVisionSafeFallbackOnJvm() {
        val bmp = newFrame(800, 360)
        // Em testes JVM/Robolectric sem biblioteca .so nativa, init() não pode lançar exceção
        OpenCvVision.init()
        val res = OpenCvVision.findTemplateOnScreen(bmp, IntArray(144), 12, 32)
        // Sem native lib, retorna null com segurança e o fallback em Kotlin assume
        assertNull(res)
        bmp.recycle()
    }
}
