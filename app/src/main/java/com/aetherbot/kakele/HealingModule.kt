package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.PointF

/**
 * v142 (Fase 2 - Modularização): Módulo dedicado de Healing (HP, MP, Cura e Alarme).
 * Isola regras de prioridade (Poção HP -> Magia de Cura -> Poção MP) e cooldowns
 * para nunca conflitar com cliques de combate ou movimentação.
 */
class HealingModule(
    private val vision: VisionModule
) {
    var isHealSpellEnabled = false
    var healSpellThreshold = 75
    var isHpPotEnabled = false
    var hpPotThreshold = 50
    var isMpPotEnabled = false
    var mpPotThreshold = 45
    var isLowHpAlertEnabled = true
    var lowHpAlertThreshold = 30

    private var lastHealSpellTime = 0L
    private var lastHpPotTime = 0L
    private var lastMpPotTime = 0L
    private var lastLowHpAlertTime = 0L
    private var lastHudCoverWarnTime = 0L
    private var lastReportedHp = -1
    private var lastReportedMp = -1

    private val healSpellCooldownMs = 1900L
    private val potionCooldownMs = 1300L
    private val lowHpAlertCooldownMs = 4000L

    fun isActive(): Boolean =
        isHealSpellEnabled || isHpPotEnabled || isMpPotEnabled || isLowHpAlertEnabled

    fun isHudCoveringVitals(
        w: Int,
        h: Int,
        hudLeft: Float,
        hudTop: Float,
        hudRight: Float,
        hudBottom: Float
    ): Boolean {
        if (hudRight <= hudLeft || hudBottom <= hudTop) return false
        return hudLeft < w * 0.205f && hudRight > w * 0.130f && hudTop < h * 0.095f && hudBottom > h * 0.018f
    }

    fun process(
        frame: Bitmap,
        now: Long,
        hudLeft: Float,
        hudTop: Float,
        hudRight: Float,
        hudBottom: Float,
        lastTapTime: Long,
        lastAnySpellCastTime: Long,
        canTap: (Long) -> Boolean,
        hasHpPotConfig: Boolean,
        hasHealSpellConfig: Boolean,
        hasMpPotConfig: Boolean,
        hasNoManaToast: (Bitmap, Long) -> Boolean,
        resolveButton: (Bitmap, String, Long) -> PointF,
        tapUiButton: (Long, Float, Float) -> Unit,
        onMarkGlobalSpell: (Long) -> Unit,
        onVitalsUpdated: (Int, Int) -> Unit,
        onLowHpAlert: () -> Unit,
        onStatusChanged: (String) -> Unit
    ): Boolean {
        if (isHudCoveringVitals(frame.width, frame.height, hudLeft, hudTop, hudRight, hudBottom)) {
            if (isMpPotEnabled && hasMpPotConfig &&
                now - lastMpPotTime >= potionCooldownMs && (now - lastTapTime) >= 100L &&
                hasNoManaToast(frame, now)
            ) {
                val pt = resolveButton(frame, "mpPotBtn", now)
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

        val hpPct = vision.readBarPercent(frame, isHp = true)
        val mpPct = vision.readBarPercent(frame, isHp = false)

        if (hpPct != lastReportedHp || mpPct != lastReportedMp) {
            lastReportedHp = hpPct
            lastReportedMp = mpPct
            onVitalsUpdated(hpPct, mpPct)
        }

        if (isLowHpAlertEnabled && hpPct in 1..lowHpAlertThreshold) {
            if (now - lastLowHpAlertTime >= lowHpAlertCooldownMs) {
                lastLowHpAlertTime = now
                onLowHpAlert()
            }
        }

        // 1) Poção de Vida (emergência)
        if (isHpPotEnabled && hpPct in 1..hpPotThreshold && hasHpPotConfig) {
            if (now - lastHpPotTime >= potionCooldownMs && (now - lastTapTime) >= 100L) {
                val pt = resolveButton(frame, "hpPotBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastHpPotTime = now
                    onStatusChanged("Usando Poção HP ($hpPct%)!")
                    return true
                }
            }
        }

        // 2) Magia de Cura
        if (isHealSpellEnabled && hpPct in 1..healSpellThreshold && hasHealSpellConfig) {
            if (now - lastHealSpellTime >= healSpellCooldownMs && now - lastAnySpellCastTime >= 1600L && canTap(now)) {
                val pt = resolveButton(frame, "healSpellBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastHealSpellTime = now
                    onMarkGlobalSpell(now)
                    onStatusChanged("Usando Magia Cura ($hpPct%)!")
                    return true
                }
            }
        }

        // 3) Poção de Mana
        val mpNeedsPot = (mpPct in 1..mpPotThreshold) || (mpPct <= 0 && hasNoManaToast(frame, now))
        if (isMpPotEnabled && mpNeedsPot && hasMpPotConfig) {
            if (now - lastMpPotTime >= potionCooldownMs && (now - lastTapTime) >= 100L) {
                val pt = resolveButton(frame, "mpPotBtn", now)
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
}
