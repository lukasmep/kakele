package com.aetherbot.kakele

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvOverlayStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 56, 48, 48)
        }

        val title = TextView(this).apply {
            text = "KakeleBot — Bestiário"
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
            setPadding(0, 4, 0, 28)
        }

        fun makeButton(label: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                isAllCaps = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, 20)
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
        layout.addView(btnAccessibility)
        layout.addView(btnOverlay)
        layout.addView(btnAppDetails)
        layout.addView(btnOpenHud)
        layout.addView(btnCloseHud)

        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val accOn = BotService.isRunning
        val overlayOn = Settings.canDrawOverlays(this)

        tvAccessibilityStatus.text = if (accOn) {
            "Acessibilidade: LIGADA ✔"
        } else {
            "Acessibilidade: DESLIGADA ✘"
        }
        tvAccessibilityStatus.setTextColor(
            if (accOn) Color.parseColor("#2E7D32") else Color.parseColor("#C62828")
        )

        tvOverlayStatus.text = if (overlayOn) {
            "Permissão de sobrepor apps: OK ✔"
        } else {
            "Permissão de sobrepor apps: PENDENTE ✘"
        }
        tvOverlayStatus.setTextColor(
            if (overlayOn) Color.parseColor("#2E7D32") else Color.parseColor("#C62828")
        )
    }
}
