//
//  ViewController.m
//  TabletMirrorClient
//

#import "ViewController.h"
#import "MirrorClient.h"
#import "VideoView.h"

#import <QuartzCore/QuartzCore.h>
#import <dispatch/dispatch.h>

static NSString * const kLastHostKey = @"lastHost";
static NSString * const kUsbTetheringModeKey = @"usbTetheringMode";
static const uint16_t kServerPort = 8080;

// Sub-redes comuns de USB tethering para auto-descoberta.
static const char * const kUsbTetheringSubnets[] = {
    "192.168.42.",   // Android USB tethering padrão
    "192.168.43.",   // Android USB tethering alternativo
    "172.20.10.",    // iOS/macOS USB tethering
    "192.168.208.",  // Samsung USB tethering
    "192.168.212.",  // Xiaomi USB tethering
    "10.42.0.",      // Linux/outros USB tethering
    NULL
};

static const size_t kUsbTetheringSubnetCount = 6;

// Configuração de 45 FPS para o cliente iOS (otimizado para iPad 1 / A4 / 256 MB).
static const CGFloat kTargetFPS = 45.0f;
static const CFTimeInterval kFrameInterval = 1.0 / 45.0;

@interface ViewController () <MirrorClientDelegate, VideoViewDelegate, UITextFieldDelegate>
@end

@implementation ViewController {
    UIView *_connectionPanel;
    UILabel *_titleLabel;
    UITextField *_hostField;
    UIButton *_connectButton;
    UILabel *_statusLabel;
    UIButton *_usbButton;          // Botão "Conexão via Cabo (USB)"

    VideoView *_videoView;
    UIButton *_disconnectButton;
    UIButton *_zoomButton;
    UIButton *_rotateButton;

    MirrorClient *_client;
    BOOL _connecting;
    BOOL _isLandscape;
    BOOL _usbTetheringMode;        // Modo USB tethering ativo
}

#pragma mark - Ciclo de vida

- (void)loadView {
    self.view = [[UIView alloc] initWithFrame:[[UIScreen mainScreen] bounds]];
    self.view.multipleTouchEnabled = YES;
    self.view.backgroundColor = [UIColor colorWithRed:14.0f / 255.0f
                                                green:17.0f / 255.0f
                                                 blue:22.0f / 255.0f
                                                alpha:1.0f];
}

- (void)viewDidLoad {
    [super viewDidLoad];
    [self buildConnectionPanel];
    [self buildVideoView];
}

- (void)viewWillAppear:(BOOL)animated {
    [super viewWillAppear:animated];
    if (_hostField.text.length == 0) {
        NSString *savedHost = [[NSUserDefaults standardUserDefaults] stringForKey:kLastHostKey];
        if (savedHost != nil) {
            _hostField.text = savedHost;
        }
    }
    // Restaura modo USB tethering se estava ativo.
    _usbTetheringMode = [[NSUserDefaults standardUserDefaults] boolForKey:kUsbTetheringModeKey];
    if (_usbTetheringMode) {
        _statusLabel.text = @"Modo USB tethering ativo. Toque em Conectar.";
    }
}

- (void)setupInitialOrientation {
    UIInterfaceOrientation orient = [[UIApplication sharedApplication] statusBarOrientation];
    if (UIInterfaceOrientationIsLandscape(orient)) {
        _isLandscape = YES;
    } else {
        _isLandscape = NO;
    }
    [self applyOrientationLayout];
}

- (void)zoomTapped {
    _videoView.fillScreen = !_videoView.fillScreen;
    [_zoomButton setTitle:(_videoView.fillScreen ? @"Esticar" : @"Aspecto") forState:UIControlStateNormal];
}

- (void)rotateTapped {
    _isLandscape = !_isLandscape;
    [self applyOrientationLayout];
}

- (void)applyOrientationLayout {
    CGRect bounds = self.view.bounds;
    CGFloat width = bounds.size.width;
    CGFloat height = bounds.size.height;

    if (_isLandscape) {
        CGFloat viewWidth = fmaxf(width, height);
        CGFloat viewHeight = fminf(width, height);
        _videoView.transform = CGAffineTransformMakeRotation(-M_PI_2);
        _videoView.frame = CGRectMake(0, 0, viewHeight, viewWidth);
        _videoView.center = CGPointMake(width / 2.0f, height / 2.0f);
    } else {
        _videoView.transform = CGAffineTransformIdentity;
        _videoView.frame = bounds;
    }

    _connectionPanel.frame = bounds;

    // Ajusta posição dos botões
    CGFloat btnWidth = 90.0f;
    CGFloat btnHeight = 34.0f;
    CGFloat margin = 12.0f;
    CGFloat spacing = 8.0f;

    // Desconectar na direita
    _disconnectButton.frame = CGRectMake(width - margin - btnWidth, margin, btnWidth, btnHeight);
    // Zoom ao lado
    _zoomButton.frame = CGRectMake(width - margin - btnWidth - spacing - btnWidth, margin, btnWidth, btnHeight);
    // Girar ao lado
    _rotateButton.frame = CGRectMake(width - margin - btnWidth - spacing - btnWidth - spacing - btnWidth, margin, btnWidth, btnHeight);

    [self.view bringSubviewToFront:_zoomButton];
    [self.view bringSubviewToFront:_rotateButton];
    [self.view bringSubviewToFront:_disconnectButton];
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    [self applyOrientationLayout];

    CGRect bounds = self.view.bounds;
    CGFloat width = bounds.size.width;
    CGFloat height = bounds.size.height;

    CGFloat fieldWidth = fminf(380.0f, width - 40.0f);
    CGFloat centerX = width / 2.0f;
    CGFloat fieldY = height * 0.38f;

    _titleLabel.frame = CGRectMake(0.0f, height * 0.20f, width, 44.0f);
    _hostField.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY, fieldWidth, 44.0f);
    _connectButton.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY + 64.0f, fieldWidth, 52.0f);
    _usbButton.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY + 128.0f, fieldWidth, 44.0f);
    _statusLabel.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY + 186.0f, fieldWidth, 48.0f);
}

- (NSUInteger)supportedInterfaceOrientations {
    return UIInterfaceOrientationMaskLandscape;
}

- (BOOL)shouldAutorotate {
    return NO;
}

- (BOOL)prefersStatusBarHidden {
    return YES;
}

- (UIStatusBarStyle)preferredStatusBarStyle {
    return UIStatusBarStyleLightContent;
}

- (void)didReceiveMemoryWarning {
    [super didReceiveMemoryWarning];
    // 256 MB de RAM: descarta frames pendentes e imagem escondida.
    if (_client != nil) {
        [_client purgePendingFrames];
    }
    if (_videoView.hidden) {
        [_videoView clearImage];
    }
}

#pragma mark - Construção da interface

- (void)buildConnectionPanel {
    _connectionPanel = [[UIView alloc] initWithFrame:self.view.bounds];
    _connectionPanel.autoresizingMask = UIViewAutoresizingFlexibleWidth |
                                        UIViewAutoresizingFlexibleHeight;
    _connectionPanel.backgroundColor = self.view.backgroundColor;

    _titleLabel = [[UILabel alloc] initWithFrame:CGRectZero];
    _titleLabel.text = @"Tablet Mirror Client";
    _titleLabel.textColor = [UIColor whiteColor];
    _titleLabel.font = [UIFont boldSystemFontOfSize:34.0f];
    _titleLabel.textAlignment = NSTextAlignmentCenter;
    [_connectionPanel addSubview:_titleLabel];

    _hostField = [[UITextField alloc] initWithFrame:CGRectZero];
    _hostField.borderStyle = UITextBorderStyleRoundedRect;
    _hostField.backgroundColor = [UIColor whiteColor];
    _hostField.textColor = [UIColor blackColor];
    _hostField.font = [UIFont systemFontOfSize:20.0f];
    _hostField.textAlignment = NSTextAlignmentCenter;
    _hostField.placeholder = @"IP do Android (ex.: 192.168.0.10)";
    _hostField.keyboardType = UIKeyboardTypeNumbersAndPunctuation;
    _hostField.autocapitalizationType = UITextAutocapitalizationTypeNone;
    _hostField.autocorrectionType = UITextAutocorrectionTypeNo;
    _hostField.returnKeyType = UIReturnKeyDone;
    _hostField.clearButtonMode = UITextFieldViewModeWhileEditing;
    _hostField.delegate = self;
    [_connectionPanel addSubview:_hostField];

    _connectButton = [UIButton buttonWithType:UIButtonTypeSystem];
    _connectButton.backgroundColor = [UIColor colorWithRed:0.16f green:0.46f blue:0.90f alpha:1.0f];
    [_connectButton setTitle:@"Conectar" forState:UIControlStateNormal];
    [_connectButton setTitleColor:[UIColor whiteColor] forState:UIControlStateNormal];
    [_connectButton setTitleColor:[UIColor colorWithWhite:1.0f alpha:0.5f]
                         forState:UIControlStateDisabled];
    _connectButton.titleLabel.font = [UIFont boldSystemFontOfSize:22.0f];
    _connectButton.layer.cornerRadius = 8.0f;
    _connectButton.clipsToBounds = YES;
    [_connectButton addTarget:self
                       action:@selector(connectTapped)
             forControlEvents:UIControlEventTouchUpInside];
    [_connectionPanel addSubview:_connectButton];

    // Botão "Conexão via Cabo (USB)" - varre sub-redes USB tethering automaticamente.
    _usbButton = [UIButton buttonWithType:UIButtonTypeSystem];
    _usbButton.backgroundColor = [UIColor colorWithRed:0.12f green:0.65f blue:0.28f alpha:1.0f];
    [_usbButton setTitle:@"Conexão via Cabo (USB)" forState:UIControlStateNormal];
    [_usbButton setTitleColor:[UIColor whiteColor] forState:UIControlStateNormal];
    [_usbButton setTitleColor:[UIColor colorWithWhite:1.0f alpha:0.5f]
                     forState:UIControlStateDisabled];
    _usbButton.titleLabel.font = [UIFont boldSystemFontOfSize:18.0f];
    _usbButton.layer.cornerRadius = 8.0f;
    _usbButton.clipsToBounds = YES;
    [_usbButton addTarget:self
                   action:@selector(usbButtonTapped)
         forControlEvents:UIControlEventTouchUpInside];
    [_connectionPanel addSubview:_usbButton];

    _statusLabel = [[UILabel alloc] initWithFrame:CGRectZero];
    _statusLabel.textColor = [UIColor colorWithWhite:0.70f alpha:1.0f];
    _statusLabel.font = [UIFont systemFontOfSize:16.0f];
    _statusLabel.textAlignment = NSTextAlignmentCenter;
    _statusLabel.numberOfLines = 2;
    [_connectionPanel addSubview:_statusLabel];

    [self.view addSubview:_connectionPanel];
}

- (void)buildVideoView {
    _videoView = [[VideoView alloc] initWithFrame:self.view.bounds];
    _videoView.delegate = self;
    _videoView.hidden = YES;
    [self.view addSubview:_videoView];

    _disconnectButton = [UIButton buttonWithType:UIButtonTypeSystem];
    _disconnectButton.backgroundColor = [UIColor colorWithWhite:0.0f alpha:0.55f];
    [_disconnectButton setTitle:@"Desconectar" forState:UIControlStateNormal];
    [_disconnectButton setTitleColor:[UIColor whiteColor] forState:UIControlStateNormal];
    _disconnectButton.titleLabel.font = [UIFont systemFontOfSize:14.0f];
    _disconnectButton.layer.cornerRadius = 6.0f;
    _disconnectButton.clipsToBounds = YES;
    _disconnectButton.alpha = 0.45f;
    _disconnectButton.hidden = YES;
    [_disconnectButton addTarget:self
                          action:@selector(disconnectTapped)
                forControlEvents:UIControlEventTouchUpInside];
    _zoomButton = [UIButton buttonWithType:UIButtonTypeSystem];
    _zoomButton.backgroundColor = [UIColor colorWithWhite:0.0f alpha:0.55f];
    [_zoomButton setTitle:@"Aspecto" forState:UIControlStateNormal];
    [_zoomButton setTitleColor:[UIColor whiteColor] forState:UIControlStateNormal];
    _zoomButton.titleLabel.font = [UIFont systemFontOfSize:14.0f];
    _zoomButton.layer.cornerRadius = 6.0f;
    _zoomButton.clipsToBounds = YES;
    _zoomButton.alpha = 0.45f;
    _zoomButton.hidden = YES;
    [_zoomButton addTarget:self
                    action:@selector(zoomTapped)
          forControlEvents:UIControlEventTouchUpInside];
    [self.view addSubview:_zoomButton];

    _rotateButton = [UIButton buttonWithType:UIButtonTypeSystem];
    _rotateButton.backgroundColor = [UIColor colorWithWhite:0.0f alpha:0.55f];
    [_rotateButton setTitle:@"Girar" forState:UIControlStateNormal];
    [_rotateButton setTitleColor:[UIColor whiteColor] forState:UIControlStateNormal];
    _rotateButton.titleLabel.font = [UIFont systemFontOfSize:14.0f];
    _rotateButton.layer.cornerRadius = 6.0f;
    _rotateButton.clipsToBounds = YES;
    _rotateButton.alpha = 0.45f;
    _rotateButton.hidden = YES;
    [_rotateButton addTarget:self
                      action:@selector(rotateTapped)
            forControlEvents:UIControlEventTouchUpInside];
    [self.view addSubview:_rotateButton];

    [self setupInitialOrientation];
}

#pragma mark - Conexão / desconexão

- (void)connectTapped {
    if (_connecting || _client.isConnected) {
        return;
    }

    NSString *host = [_hostField.text stringByTrimmingCharactersInSet:
                      [NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (host.length == 0) {
        _statusLabel.text = @"Digite o IP do celular Android.";
        return;
    }

    [_hostField resignFirstResponder];
    [[NSUserDefaults standardUserDefaults] setObject:host forKey:kLastHostKey];
    [[NSUserDefaults standardUserDefaults] synchronize];

    _connecting = YES;
    _connectButton.enabled = NO;
    _statusLabel.text = @"Conectando...";

    MirrorClient *client = [[MirrorClient alloc] init];
    client.delegate = self;
    _client = client;

    dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT, 0), ^{
        NSString *errorMessage = [client connectToHost:host port:kServerPort];
        dispatch_async(dispatch_get_main_queue(), ^{
            _connecting = NO;
            _connectButton.enabled = YES;

            if (errorMessage != nil) {
                if (_client == client) {
                    client.delegate = nil;
                    [client disconnect];
                    _client = nil;
                }
                _statusLabel.text = errorMessage;
            } else if (_client == client) {
                _statusLabel.text = @"";
                [self showStreaming];
            } else {
                client.delegate = nil;
                [client disconnect];
            }
        });
    });
}

// Varredura rápida de sub-redes USB tethering comuns.
- (NSString *)scanUsbTetheringSubnets {
    for (size_t i = 0; i < kUsbTetheringSubnetCount; i++) {
        const char *subnet = kUsbTetheringSubnets[i];
        // Tenta IPs comuns: .1 (gateway), .100-.110 (DHCP range comum)
        for (int lastOctet = 1; lastOctet <= 110; lastOctet++) {
            if (lastOctet != 1 && (lastOctet < 100 || lastOctet > 110)) continue;
            
            char ipBuffer[32];
            snprintf(ipBuffer, sizeof(ipBuffer), "%s%d", subnet, lastOctet);
            NSString *ip = [NSString stringWithUTF8String:ipBuffer];
            
            // Tenta conectar com timeout curto (500ms).
            MirrorClient *testClient = [[MirrorClient alloc] init];
            NSString *error = [testClient connectToHost:ip port:kServerPort];
            if (error == nil) {
                [testClient disconnect];
                return [NSString stringWithUTF8String:ipBuffer];
            }
            [testClient disconnect];
        }
    }
    return nil;
}

// Botão "Conexão via Cabo (USB)" - varre sub-redes USB tethering comuns.
- (void)usbButtonTapped {
    if (_connecting || _client.isConnected) {
        return;
    }

    _usbTetheringMode = YES;
    _usbButton.enabled = NO;
    _connectButton.enabled = NO;
    _statusLabel.text = @"Procurando interface USB tethering...";

    dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT, 0), ^{
        NSString *foundIp = [self scanUsbTetheringSubnets];
        dispatch_async(dispatch_get_main_queue(), ^{
            _usbButton.enabled = YES;
            _connectButton.enabled = YES;

            if (foundIp) {
                _hostField.text = foundIp;
                _usbTetheringMode = YES;
                [[NSUserDefaults standardUserDefaults] setBool:YES forKey:kUsbTetheringModeKey];
                [[NSUserDefaults standardUserDefaults] synchronize];
                _statusLabel.text = [NSString stringWithFormat:@"USB detectado: %@. Toque em Conectar.", foundIp];
            } else {
                _usbTetheringMode = NO;
                _statusLabel.text = @"Nenhuma interface USB tethering encontrada. Digite o IP manualmente.";
            }
        });
    });
}

- (void)showStreaming {
    [_videoView clearImage];
    _connectionPanel.hidden = YES;
    _videoView.hidden = NO;
    _disconnectButton.hidden = NO;
    _zoomButton.hidden = NO;
    _rotateButton.hidden = NO;
    [self.view bringSubviewToFront:_zoomButton];
    [self.view bringSubviewToFront:_rotateButton];
    [self.view bringSubviewToFront:_disconnectButton];
}

- (void)disconnectTapped {
    [self disconnectAndShowPanelWithMessage:@""];
}

- (void)disconnectAndShowPanelWithMessage:(NSString *)message {
    MirrorClient *client = _client;
    _client = nil;
    if (client != nil) {
        client.delegate = nil;
        [client disconnect];
    }

    _connecting = NO;
    _connectButton.enabled = YES;
    _usbButton.enabled = YES;
    _usbTetheringMode = NO;

    [_videoView clearImage];
    _videoView.hidden = YES;
    _disconnectButton.hidden = YES;
    _zoomButton.hidden = YES;
    _rotateButton.hidden = YES;
    _connectionPanel.hidden = NO;
    _statusLabel.text = (message != nil) ? message : @"";
}

#pragma mark - UITextFieldDelegate

- (BOOL)textFieldShouldReturn:(UITextField *)textField {
    [textField resignFirstResponder];
    [self connectTapped];
    return YES;
}

#pragma mark - MirrorClientDelegate

- (void)mirrorClient:(MirrorClient *)client didReceiveImage:(UIImage *)image {
    if (client != _client) {
        return;
    }
    [_videoView displayImage:image];
}

- (void)mirrorClient:(MirrorClient *)client didDisconnectWithError:(NSString *)message {
    if (client != _client) {
        return;
    }
    [self disconnectAndShowPanelWithMessage:message];
}

#pragma mark - VideoViewDelegate

- (void)videoView:(VideoView *)videoView
      touchAction:(NSString *)action
             slot:(NSUInteger)slot
              atX:(CGFloat)x
                y:(CGFloat)y {
    [_client sendTouchAction:action slot:slot x:x y:y];
}

@end
