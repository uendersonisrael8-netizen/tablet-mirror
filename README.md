# Tablet Mirror

Espelhamento de jogos em modo tablet entre um celular Android (Host) e um iPad 1 com iOS 7.1.2 (Cliente).

## Estrutura

- `android-host/`: app Android (Kotlin) que cria o VirtualDisplay 1024x768 @ 160 dpi, transmite JPEG por TCP na porta 8080 e injeta os toques recebidos. Com o Shizuku ativo, o Roblox é lançado diretamente no VirtualDisplay (`IActivityTaskManager` + `setLaunchDisplayId`) e os toques multitouch são injetados no display virtual via `InputManager`; sem o Shizuku, o app usa o `AccessibilityService` e o espelhamento ajustado como fallback.
- `ios-client/`: app nativo iOS 7 (Objective-C, ARMv7) que exibe o vídeo e envia os toques multi-toque por slots.
- `.github/workflows/build.yml`: compila o APK e o IPA e publica ambos na aba **Releases**.

## Build local

### Android
Requer JDK 17 e Android SDK 34:

```bash
cd android-host
./gradlew assembleRelease
# APK assinado: app/build/outputs/apk/release/app-release.apk
```

O APK de release é assinado com `android-host/app/release.keystore` (alias `mirrorhost`, senha `android`), versionado no repositório para o GitHub Actions assinar automaticamente o build.

### iOS 7 (iPad 1 / ARMv7)
Requer Theos com o SDK `iPhoneOS7.1.sdk` em `$THEOS/sdks` e `ldid` no PATH:

```bash
cd ios-client
make ipa
# IPA: MirrorClient-iOS7.ipa (Payload/MirrorClient.app)
```

## Releases

Cada push na branch `main` (ou execução manual do workflow) gera uma release `v1.0.<run_number>` com:

- `TabletMirrorHost-release.apk`
- `MirrorClient-iOS7.ipa`

## Observações de uso

- No Android, inicie o modo tablet. Para o modo tablet real (Roblox no VirtualDisplay 1024x768 @ 160 dpi e toque direto no display virtual), instale e inicie o **Shizuku** (via root ou depuração sem fio) e conceda a permissão pelo botão **Conceder permissão do Shizuku** / **Verificar Shizuku**.
- Com o Shizuku ativo, ao ligar o Modo Tablet o app força `wm size 768x1024` + `wm density 160` no display padrão (via `IWindowManager`), para que a tela capturada pelo MediaProjection tenha a proporção 4:3 de tablet e preencha 100% do iPad sem faixas pretas. Ao parar o serviço, sair do app ou desligar o Modo Tablet, o app restaura automaticamente (`wm size reset` + `wm density reset`).
- O serviço de Acessibilidade "Controle remoto de toques" é opcional: funciona como fallback de injeção de toque e permite verificar em qual display a janela do Roblox abriu; sem o Shizuku, o app usa o espelhamento ajustado para 1024x768.
- O iPad e o celular precisam estar na mesma rede Wi-Fi; o IP e a porta aparecem na tela do app Android.
- Para Android 8/9 (API 26–28), `MotionEvent` não possui `displayId`; nesses casos a injeção no display virtual cai no fallback por Acessibilidade.
