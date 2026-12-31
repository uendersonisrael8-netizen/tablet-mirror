# Tablet Mirror

Espelhamento de jogos em modo tablet entre um celular Android (Host) e um iPad 1 com iOS 7.1.2 (Cliente).

## Estrutura

- `android-host/`: app Android (Kotlin) que cria o VirtualDisplay 1024x768 @ 160 dpi, transmite JPEG por TCP na porta 8080 e injeta os toques recebidos via `AccessibilityService`.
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

- No Android, ative o serviço de Acessibilidade "Controle remoto de toques" e inicie o modo tablet.
- O iPad e o celular precisam estar na mesma rede Wi-Fi; o IP e a porta aparecem na tela do app Android.
- O Roblox roda no display padrão do celular; o VirtualDisplay apenas espelha a tela. Para o Roblox exibir a interface de tablet é necessário privilégio (root/Shizuku/ADB) para alterar as métricas do display, conforme documentado no código do `TabletModeService`.
