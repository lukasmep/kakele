---
name: aetherbot-router
description: Roteia pedidos do AetherBot para tocar apenas nos arquivos do módulo solicitado.
---

Quando o usuário pedir uma alteração, classifique o domínio e restrinja o escopo aos arquivos listados abaixo:

- **Cura / HP / MP / Poções**:
  - `app/src/main/java/com/aetherbot/kakele/HealingModule.kt`
  - `app/src/main/java/com/aetherbot/kakele/BotService.kt` (apenas hooks de estado/HUD/preferências de cura, se necessário)
  - `app/src/main/java/com/aetherbot/kakele/BestiaryEngine.kt` (apenas integração do ciclo de cura, se necessário)
- **Pesca**:
  - `app/src/main/java/com/aetherbot/kakele/FishingTracker.kt`
  - `app/src/main/java/com/aetherbot/kakele/BotService.kt` (apenas captura/HUD da pesca, se necessário)
- **Rotas / Cave / Mapa**:
  - `app/src/main/java/com/aetherbot/kakele/RouteNavigator.kt`
  - `app/src/main/java/com/aetherbot/kakele/BotService.kt`
- **Combate / Alvo / Magias**:
  - `app/src/main/java/com/aetherbot/kakele/TargetingModule.kt`
  - `app/src/main/java/com/aetherbot/kakele/BestiaryEngine.kt`
- **Captura / Visão**:
  - `app/src/main/java/com/aetherbot/kakele/ScreenCaptureService.kt`
  - `app/src/main/java/com/aetherbot/kakele/VisionModule.kt`
  - `app/src/main/java/com/aetherbot/kakele/OpenCvVision.kt`
- **Build / Assinatura / CI**:
  - `.github/workflows/android.yml`
  - `app/build.gradle`

Regras de execução:
1. Leia primeiro apenas os arquivos do domínio escolhido.
2. Se for preciso mexer em `BestiaryEngine.kt` ou `BotService.kt`, altere só os trechos/funções relevantes.
3. Não rode buscas amplas em pastas de referência a menos que o domínio exija.
4. Abra PR/alteração focada para o workflow do GitHub Actions validar o build.
