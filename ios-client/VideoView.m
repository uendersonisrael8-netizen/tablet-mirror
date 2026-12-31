//
//  VideoView.m
//  TabletMirrorClient
//

#import "VideoView.h"

#import <QuartzCore/QuartzCore.h>
#import <math.h>

/// Resolução lógica do VirtualDisplay do Android (1024x768).
static const CGFloat kVirtualWidth = 1024.0f;
static const CGFloat kVirtualHeight = 768.0f;

/// Slots fixos de dedo (0 a 4), o mesmo limite do RemoteTouchService.
static const NSUInteger kMaxTouchSlots = 5;

@implementation VideoView {
    // Cada posição guarda o UITouch * ativo naquele slot ou [NSNull null].
    // Slots nunca são compactados: o dedo 0 continua no slot 0 mesmo quando
    // outros dedos descem ou sobem.
    NSMutableArray *_slotTouches;
}

- (id)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (self) {
        _slotTouches = [[NSMutableArray alloc] initWithCapacity:kMaxTouchSlots];
        for (NSUInteger i = 0; i < kMaxTouchSlots; i++) {
            [_slotTouches addObject:[NSNull null]];
        }

        self.backgroundColor = [UIColor blackColor];
        self.opaque = YES;
        self.userInteractionEnabled = YES;
        // Vários dedos simultâneos sem espera pelo reconhecimento de gestos.
        self.multipleTouchEnabled = YES;
        self.exclusiveTouch = NO;
        self.autoresizingMask = UIViewAutoresizingFlexibleWidth |
                                UIViewAutoresizingFlexibleHeight;
        self.layer.contentsGravity = kCAGravityResizeAspect;
        self.layer.backgroundColor = [UIColor blackColor].CGColor;
        self.layer.contentsScale = [UIScreen mainScreen].scale;
        _fillScreen = NO;
    }
    return self;
}

- (void)setFillScreen:(BOOL)fillScreen {
    _fillScreen = fillScreen;
    self.layer.contentsGravity = fillScreen ? kCAGravityResize : kCAGravityResizeAspect;
}

- (void)displayImage:(UIImage *)image {
    if (image == nil) {
        return;
    }
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    self.layer.contents = (__bridge id)image.CGImage;
    [CATransaction commit];
}

- (void)clearImage {
    [self clearTouchSlots];
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    self.layer.contents = nil;
    [CATransaction commit];
}

- (void)setHidden:(BOOL)hidden {
    [super setHidden:hidden];
    if (hidden) {
        // Não envia UP: a conexão já está sendo encerrada ao esconder o vídeo
        // (o servidor Android solta os dedos quando o socket fecha).
        [self clearTouchSlots];
    }
}

#pragma mark - Gestos nativos

// Nenhum UIGestureRecognizer (scroll, pinch, tap, double-tap) é anexado a
// esta view, então não há delaysTouchesBegan nem atraso de toque duplo.
// Retornar NO garante que qualquer recognizer que venha a ser anexado não
// intercepte os toques do jogo.
- (BOOL)gestureRecognizerShouldBegin:(UIGestureRecognizer *)gestureRecognizer {
    return NO;
}

#pragma mark - Slots de toque

- (void)clearTouchSlots {
    for (NSUInteger i = 0; i < kMaxTouchSlots; i++) {
        [_slotTouches replaceObjectAtIndex:i withObject:[NSNull null]];
    }
}

- (NSInteger)slotForTouch:(UITouch *)touch {
    for (NSUInteger i = 0; i < kMaxTouchSlots; i++) {
        if ([_slotTouches objectAtIndex:i] == touch) {
            return (NSInteger)i;
        }
    }
    return NSNotFound;
}

- (NSInteger)allocateSlotForTouch:(UITouch *)touch {
    for (NSUInteger i = 0; i < kMaxTouchSlots; i++) {
        if ([_slotTouches objectAtIndex:i] == [NSNull null]) {
            [_slotTouches replaceObjectAtIndex:i withObject:touch];
            return (NSInteger)i;
        }
    }
    return NSNotFound;
}

#pragma mark - Toques

- (CGPoint)virtualPointForTouch:(UITouch *)touch {
    CGPoint location = [touch locationInView:self];
    CGSize size = self.bounds.size;
    if (size.width <= 0.0f || size.height <= 0.0f) {
        return CGPointZero;
    }

    // O frame é desenhado com kCAGravityResizeAspect (letterbox se a proporção
    // da tela diferir de 4:3) ou kCAGravityResize (stretch).
    CGFloat drawnWidth, drawnHeight, originX, originY;

    if (self.fillScreen) {
        drawnWidth = size.width;
        drawnHeight = size.height;
        originX = 0.0f;
        originY = 0.0f;
    } else {
        CGFloat scale = fminf(size.width / kVirtualWidth, size.height / kVirtualHeight);
        drawnWidth = kVirtualWidth * scale;
        drawnHeight = kVirtualHeight * scale;
        originX = (size.width - drawnWidth) / 2.0f;
        originY = (size.height - drawnHeight) / 2.0f;
    }

    CGFloat x = ((location.x - originX) / drawnWidth) * kVirtualWidth;
    CGFloat y = ((location.y - originY) / drawnHeight) * kVirtualHeight;
    x = fmaxf(0.0f, fminf(kVirtualWidth - 1.0f, x));
    y = fmaxf(0.0f, fminf(kVirtualHeight - 1.0f, y));
    return CGPointMake(x, y);
}

- (void)notifyAction:(NSString *)action
                slot:(NSUInteger)slot
            forTouch:(UITouch *)touch {
    CGPoint point = [self virtualPointForTouch:touch];
    id<VideoViewDelegate> delegate = self.delegate;
    [delegate videoView:self
            touchAction:action
                   slot:slot
                    atX:point.x
                      y:point.y];
}

- (void)touchesBegan:(NSSet *)touches withEvent:(UIEvent *)event {
    for (UITouch *touch in touches) {
        if ([self slotForTouch:touch] != NSNotFound) {
            continue;
        }
        NSInteger slot = [self allocateSlotForTouch:touch];
        if (slot == NSNotFound) {
            // Mais de 5 dedos simultâneos: ignora os excedentes.
            continue;
        }
        [self notifyAction:@"DOWN" slot:(NSUInteger)slot forTouch:touch];
    }
}

- (void)touchesMoved:(NSSet *)touches withEvent:(UIEvent *)event {
    for (UITouch *touch in touches) {
        NSInteger slot = [self slotForTouch:touch];
        if (slot == NSNotFound) {
            // Dedo que começou com todos os slots ocupados e só agora ganhou
            // um slot livre: inicia o toque a partir da posição atual.
            slot = [self allocateSlotForTouch:touch];
            if (slot == NSNotFound) {
                continue;
            }
            [self notifyAction:@"DOWN" slot:(NSUInteger)slot forTouch:touch];
        }
        [self notifyAction:@"MOVE" slot:(NSUInteger)slot forTouch:touch];
    }
}

- (void)finishTouches:(NSSet *)touches {
    for (UITouch *touch in touches) {
        NSInteger slot = [self slotForTouch:touch];
        if (slot == NSNotFound) {
            continue;
        }
        [self notifyAction:@"UP" slot:(NSUInteger)slot forTouch:touch];
        [_slotTouches replaceObjectAtIndex:(NSUInteger)slot withObject:[NSNull null]];
    }
}

- (void)touchesEnded:(NSSet *)touches withEvent:(UIEvent *)event {
    [self finishTouches:touches];
}

- (void)touchesCancelled:(NSSet *)touches withEvent:(UIEvent *)event {
    [self finishTouches:touches];
}

@end
