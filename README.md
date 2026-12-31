# Tablet Mirror

Espelhamento de jogos em modo tablet entre um celular Android (Host) e um iPad 1 com iOS 7.1.2 (Cliente).

## Novidades v2.0 (2025)

- **Conexão via Cabo (USB Tethering / IP Direto)** — Botão "Conexão via Cabo (USB)" no iPad que varre automaticamente sub-redes comuns de USB tethering (192.168.42.x, 192.168.43.x, 172.20.10.x, etc.) e preenche o IP do gateway Android. O servidor escuta em `0.0.0.0` (inclui interfaces `rndis0`/`usb0`) — não exige Wi-Fi.
- **45 FPS Estáveis / Latência Mínima (iPad 1 / A4 / 256 MB)** — Encoder H.264 Baseline @ Level 3.1 via MediaCodec no Android (hardware encoding), **45 FPS**, keyframe interval = 1, resolução **800x600** (4:3), **bitrate fixo 4 Mbps** (otimizado para iPad 1 / 256 MB / cabo USB). No iPad, loop de leitura em `DISPATCH_QUEUE_PRIORITY_HIGH`, `TCP_NODELAY`, decodificação imediata com `CATransaction` + `kCAGravityResizeAspect`, zero-buffer frame dropping (descarte imediato de frames atrasados), toque em thread separada `DISPATCH_QUEUE_PRIORITY_HIGH`, contador discreto de FPS no canto da tela.
- **Modo Tablet Automático (Shizuku)** — Resolução **800x600 (4:3)** via `wm size 1200x1600` + `wm density 320` aplicado antes do VirtualDisplay; restaura `wm size reset` + `wm density reset` ao desconectar.

## Estrutura

- `android-host/`: app Android (Kotlin) — VirtualDisplay **800x600 @ 160 dpi** (4:3), MediaCodec H.264 Baseline @ Level 3.1 @ **45 FPS**, **bitrate fixo 4 Mbps**, TCP porta 8080. Injeção de toque via Shizuku (`IInputManager.injectInputEvent`) ou fallback AccessibilityService.
- `ios-client/`: app nativo iOS 7 (Objective-C, ARMv7) — decodificação JPEG/H.264, renderização `CATransaction` + `kCAGravityResizeAspect`, `TCP_NODELAY`, `SO_NOSIGPIPE`, buffers 32KB, zero-buffer frame dropping, toques em thread `DISPATCH_QUEUE_PRIORITY_HIGH`, contador discreto de FPS no canto da tela.
- `.github/workflows/build.yml`: compila APK e IPA, publica em **Releases**.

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

Cada push na branch `main` (ou execução manual do workflow) gera uma release `v2.0.<run_number>` com:

- `TabletMirrorHost-release.apk`
- `MirrorClient-iOS7.ipa`

## Observações de uso

- No Android, inicie o modo tablet. Para o modo tablet real (Roblox no VirtualDisplay **800x600 @ 160 dpi** @ **45 FPS** e toque direto no display virtual), instale e inicie o **Shizuku** (via root ou depuração sem fio) e conceda a permissão pelo botão **Conceder permissão do Shizuku** / **Verificar Shizuku**.
- Com o Shizuku ativo, ao ligar o Modo Tablet o app força `wm size 1200x1600` + `wm density 320` no display padrão (via `IWindowManager`), para que a tela capturada pelo MediaProjection tenha a proporção 4:3 de tablet (~600dp de smallest width, reconhecida como tablet sem o alerta de tamanho incompatível / pop-ups gigantes que a densidade 160 disparava em jogos como o Roblox) e preencha 100% do iPad sem faixas pretas. O override é aplicado **antes** de iniciar o VirtualDisplay/captura e a `MainActivity` usa `configChanges` para não reiniciar quando a tela muda, evitando derrubar a transmissão. Ao parar o serviço, sair do app ou desligar o Modo Tablet, o app restaura automaticamente (`wm size reset` + `wm density reset`). A resolução/densidade podem ser ajustadas nas constantes `TABLET_DISPLAY_*` em `ShizukuBridge.kt`.
- O serviço de Acessibilidade "Controle remoto de toques" é opcional: funciona como fallback de injeção de toque e permite verificar em qual display a janela do Roblox abriu; sem o Shizuku, o app usa o espelhamento ajustado para **800x600 @ 45 FPS**.
- **Conexão via Cabo (USB)**: No iPad, toque em "Conexão via Cabo (USB)" — o app varre sub-redes USB tethering comuns (192.168.42.x, 192.168.43.x, 172.20.10.x, 192.168.208.x, 192.168.212.x, 10.42.0.x) e preenche o IP. O servidor Android escuta em `0.0.0.0` (inclui `rndis0`/`usb0`) — não exige Wi-Fi.
- O iPad e o celular precisam estar na mesma rede (Wi-Fi ou USB tethering); o IP e a porta aparecem na tela do app Android.
- Para Android 8/9 (API 26–28), `MotionEvent` não possui `displayId`; nesses casos a injeção no display virtual cai no fallback por Acessibilidade.
