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
static const uint16_t kServerPort = 8080;

@interface ViewController () <MirrorClientDelegate, VideoViewDelegate, UITextFieldDelegate>
@end

@implementation ViewController {
    UIView *_connectionPanel;
    UILabel *_titleLabel;
    UITextField *_hostField;
    UIButton *_connectButton;
    UILabel *_statusLabel;

    VideoView *_videoView;
    UIButton *_disconnectButton;

    MirrorClient *_client;
    BOOL _connecting;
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
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];

    CGRect bounds = self.view.bounds;
    CGFloat width = bounds.size.width;
    CGFloat height = bounds.size.height;

    _connectionPanel.frame = bounds;
    _videoView.frame = bounds;
    _disconnectButton.frame = CGRectMake(width - 128.0f, 12.0f, 116.0f, 34.0f);

    CGFloat fieldWidth = 380.0f;
    CGFloat centerX = width / 2.0f;
    CGFloat fieldY = height * 0.38f;

    _titleLabel.frame = CGRectMake(0.0f, height * 0.20f, width, 44.0f);
    _hostField.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY, fieldWidth, 44.0f);
    _connectButton.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY + 64.0f, fieldWidth, 52.0f);
    _statusLabel.frame = CGRectMake(centerX - fieldWidth / 2.0f, fieldY + 132.0f, fieldWidth, 48.0f);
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
    [self.view addSubview:_disconnectButton];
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

- (void)showStreaming {
    [_videoView clearImage];
    _connectionPanel.hidden = YES;
    _videoView.hidden = NO;
    _disconnectButton.hidden = NO;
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

    [_videoView clearImage];
    _videoView.hidden = YES;
    _disconnectButton.hidden = YES;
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
