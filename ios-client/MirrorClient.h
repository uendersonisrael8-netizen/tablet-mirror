//
//  MirrorClient.h
//  TabletMirrorClient (iPad 1 / iOS 7.0 / ARMv7)
//
//  Cliente TCP para o servidor Android (porta 8080).
//  Protocolo:
//   - Servidor -> iPad: [4 bytes big-endian: tamanho do JPEG] + [bytes JPEG]
//   - iPad -> Servidor: linhas "DOWN,slot,x,y\n", "MOVE,slot,x,y\n",
//     "UP,slot,x,y\n" (slot de 0 a 4, coordenadas em 1024x768)
//

#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

@class MirrorClient;

@protocol MirrorClientDelegate <NSObject>
- (void)mirrorClient:(MirrorClient *)client didReceiveImage:(UIImage *)image;
- (void)mirrorClient:(MirrorClient *)client didDisconnectWithError:(NSString *)message;
@end

@interface MirrorClient : NSObject

@property (nonatomic, weak) id<MirrorClientDelegate> delegate;
@property (nonatomic, readonly, getter=isConnected) BOOL connected;

/// Tenta conectar (bloqueante, timeout de 5s). Retorna nil em caso de sucesso
/// ou uma mensagem de erro em português. Deve ser chamado fora da main thread.
- (NSString *)connectToHost:(NSString *)host port:(uint16_t)port;

/// Envia um comando de toque no formato esperado pelo RemoteTouchService:
/// "ACAO,slot,x,y\n" (slot de 0 a 4). O socket usa TCP_NODELAY para entrega
/// imediata de cada evento.
- (void)sendTouchAction:(NSString *)action
                   slot:(NSUInteger)slot
                      x:(CGFloat)x
                      y:(CGFloat)y;

/// Encerra a conexão e a thread de leitura sem disparar callbacks de delegate.
- (void)disconnect;

/// Descarta o frame pendente (usado em avisos de memória).
- (void)purgePendingFrames;

@end
