# TabletMirrorClient - iPad 1 (ARMv7, iOS 7.0)
# Compilado com Theos + iOS 7.1 SDK.
#
# Uso:
#   make            -> compila o .app
#   make ipa        -> assina com ldid e gera MirrorClient-iOS7.ipa na raiz de ios-client/
#   make clean      -> limpa os artefatos
#
# O SDK iPhoneOS7.1.sdk deve estar em $THEOS/sdks (no GitHub Actions ele é
# baixado automaticamente pelo workflow .github/workflows/build.yml).
# Se o seu Theos usar outro SDK 7.x, troque "7.1" em TARGET pelo SDK instalado
# em $THEOS/sdks (ex.: 7.0.4).

TARGET := iphone:clang:7.1:7.0
ARCHS := armv7

include $(THEOS)/makefiles/common.mk

APPLICATION_NAME := TabletMirrorClient
# Nome do bundle gerado: MirrorClient.app (o executável continua TabletMirrorClient,
# conforme CFBundleExecutable em Resources/Info.plist).
TabletMirrorClient_BUNDLE_NAME := MirrorClient

TabletMirrorClient_FILES := main.m AppDelegate.m ViewController.m VideoView.m MirrorClient.m
TabletMirrorClient_FRAMEWORKS := UIKit Foundation CoreGraphics QuartzCore CFNetwork
TabletMirrorClient_CFLAGS := -fobjc-arc -O2 -Wall -Wno-unused-parameter
TabletMirrorClient_LDFLAGS := -dead_strip

include $(THEOS_MAKE_PATH)/application.mk

IPA_NAME := MirrorClient-iOS7.ipa
APP_BUNDLE := MirrorClient.app
APP_BINARY := TabletMirrorClient

# Gera um .ipa (Payload/MirrorClient.app) assinado ad-hoc com ldid -S,
# pronto para instalar via AppSync Unified no iPad 1.
ipa: package
	@rm -rf "$(THEOS_STAGING_DIR)/Payload" "$(THEOS_PROJECT_DIR)/$(IPA_NAME)"
	@mkdir -p "$(THEOS_STAGING_DIR)/Payload"
	@cp -R "$(THEOS_STAGING_DIR)/Applications/$(APP_BUNDLE)" "$(THEOS_STAGING_DIR)/Payload/$(APP_BUNDLE)"
	@ldid -S "$(THEOS_STAGING_DIR)/Payload/$(APP_BUNDLE)/$(APP_BINARY)"
	@cd "$(THEOS_STAGING_DIR)" && zip -qry "$(THEOS_PROJECT_DIR)/$(IPA_NAME)" Payload
	@echo "IPA gerado: $(THEOS_PROJECT_DIR)/$(IPA_NAME)"

.PHONY: ipa
