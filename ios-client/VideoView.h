//
//  VideoView.h
//  TabletMirrorClient
//
//  UIView dedicada ao vídeo (CALayer.contents) e à captura de toques.
//  Suporta até 5 dedos simultâneos, cada um preso a um slot fixo (0 a 4).
//

#import <UIKit/UIKit.h>

@class VideoView;

@protocol VideoViewDelegate <NSObject>
- (void)videoView:(VideoView *)videoView
      touchAction:(NSString *)action
             slot:(NSUInteger)slot
              atX:(CGFloat)x
                y:(CGFloat)y;
@end

@interface VideoView : UIView

@property (nonatomic, weak) id<VideoViewDelegate> delegate;

/// Define se o vídeo deve preencher 100% da tela (Stretch) ou manter a proporção (Aspect).
@property (nonatomic, assign) BOOL fillScreen;

/// Renderiza um frame JPEG decodificado. Deve ser chamado na main thread.
- (void)displayImage:(UIImage *)image;

/// Remove o frame atual da camada e descarta os slots de toque ativos.
- (void)clearImage;

@end
