package com.aetherbot.kakele

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 1400
    }

    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvCaptureStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 56, 48, 48)
        }

        val title = TextView(this).apply {
            text = "AetherBot — Kakele v142"
            textSize = 24f
            setTextColor(Color.parseColor("#333333"))
            setPadding(0, 0, 0, 20)
        }

        tvAccessibilityStatus = TextView(this).apply {
            textSize = 16f
            setPadding(0, 4, 0, 4)
        }

        tvOverlayStatus = TextView(this).apply {
            textSize = 16f
            setPadding(0, 4, 0, 4)
        }

        tvCaptureStatus = TextView(this).apply {
            textSize = 16f
            setPadding(0, 4, 0, 24)
        }

        fun makeButton(label: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                isAllCaps = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, 18)
                }
                setOnClickListener { onClick() }
            }
        }

        val btnAccessibility = makeButton("1) ATIVAR ACESSIBILIDADE (OBRIGATÓRIO)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        val btnOverlay = makeButton("2) PERMITIR SOBREPOR APPS (OVERLAY)") {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        val btnFastCapture = makeButton("3) ATIVAR CAPTURA RÁPIDA (MEDIAPROJECTION)") {
            if (ScreenCaptureService.isActive) {
                ScreenCaptureService.stop(this)
                Toast.makeText(this, "Captura rápida desligada.", Toast.LENGTH_SHORT).show()
                updateStatus()
            } else {
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mgr.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
            }
        }

        val btnAppDetails = makeButton("SE ESTIVER BLOQUEADO: DETALHES DO APP") {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        val btnOpenHud = makeButton("ABRIR HUD FLUTUANTE") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Permita sobrepor apps primeiro!", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            if (!BotService.isRunning) {
                Toast.makeText(this, "Ative a Acessibilidade do KakeleBot primeiro!", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            BotService.requestShowHud()
            Toast.makeText(this, "HUD aberto!", Toast.LENGTH_SHORT).show()
        }

        val btnCloseHud = makeButton("FECHAR HUD FLUTUANTE") {
            if (BotService.isRunning) {
                BotService.requestHideHud()
                Toast.makeText(this, "HUD fechado!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Serviço já está desligado.", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(title)
        layout.addView(tvAccessibilityStatus)
        layout.addView(tvOverlayStatus)
        layout.addView(tvCaptureStatus)
        layout.addView(btnAccessibility)
        layout.addView(btnOverlay)
        layout.addView(btnFastCapture)
        layout.addView(btnAppDetails)
        layout.addView(btnOpenHud)
        layout.addView(btnCloseHud)

        setContentView(layout)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                ScreenCaptureService.start(this, resultCode, data)
                Toast.makeText(this, "Captura rápida (MediaProjection) ativada!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Permissão de captura negada (usando modo padrão).", Toast.LENGTH_SHORT).show()
            }
            updateStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val accOn = BotService.isRunning
        val overlayOn = Settings.canDrawOverlays(this)
        val capOn = ScreenCaptureService.isActive

        tvAccessibilityStatus.text = if (accOn) "Acessibilidade: LIGADA ✔" else "Acessibilidade: DESLIGADA ✘"
        tvAccessibilityStatus.setTextColor(if (accOn) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))

        tvOverlayStatus.text = if (overlayOn) "Permissão de sobrepor apps: OK ✔" else "Permissão de sobrepor apps: PENDENTE ✘"
        tvOverlayStatus.setTextColor(if (overlayOn) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))

        tvCaptureStatus.text = if (capOn) "Captura Rápida (MediaProjection): ATIVA ✔" else "Captura Rápida: INATIVA (modo padrão)"
        tvCaptureStatus.setTextColor(if (capOn) Color.parseColor("#2E7D32") else Color.parseColor("#B45309"))
    }
}
