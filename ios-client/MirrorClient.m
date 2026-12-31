//
//  MirrorClient.m
//  TabletMirrorClient
//

#import "MirrorClient.h"

#import <arpa/inet.h>
#import <dispatch/dispatch.h>
#import <errno.h>
#import <fcntl.h>
#import <math.h>
#import <netdb.h>
#import <netinet/in.h>
#import <netinet/tcp.h>
#import <stdio.h>
#import <string.h>
#import <sys/select.h>
#import <sys/socket.h>
#import <sys/time.h>
#import <unistd.h>

/// Limite de seguranÃ§a para o tamanho de um frame JPEG recebido (4 MB).
static const uint32_t kMaxFrameSize = 4u * 1024u * 1024u;

@implementation MirrorClient {
    int _socketFD;
    BOOL _connected;
    NSUInteger _sessionID;

    // CoalescÃªncia de frames: apenas o frame mais recente fica pendente.
    UIImage *_pendingImage;
    BOOL _renderScheduled;
}

- (id)init {
    self = [super init];
    if (self) {
        _socketFD = -1;
    }
    return self;
}

- (void)dealloc {
    if (_socketFD >= 0) {
        shutdown(_socketFD, SHUT_RDWR);
        close(_socketFD);
        _socketFD = -1;
    }
}

- (BOOL)isConnected {
    @synchronized(self) {
        return _connected;
    }
}

#pragma mark - ConexÃ£o

- (NSString *)connectToHost:(NSString *)host port:(uint16_t)port {
    NSString *trimmed = [host stringByTrimmingCharactersInSet:
                         [NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (trimmed.length == 0) {
        return @"Informe o IP do celular Android.";
    }

    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;

    char portBuffer[16];
    snprintf(portBuffer, sizeof(portBuffer), "%u", (unsigned)port);

    struct addrinfo *addresses = NULL;
    if (getaddrinfo([trimmed UTF8String], portBuffer, &hints, &addresses) != 0 ||
        addresses == NULL) {
        return @"IP invÃ¡lido.";
    }

    int fd = -1;
    for (struct addrinfo *addr = addresses; addr != NULL; addr = addr->ai_next) {
        int candidate = socket(addr->ai_family, addr->ai_socktype, addr->ai_protocol);
        if (candidate < 0) {
            continue;
        }

        // Baixa latÃªncia para vÃ­deo e toques: TCP_NODELAY faz cada
        // DOWN/MOVE/UP sair imediatamente (sem espera do algoritmo de Nagle);
        // SO_NOSIGPIPE evita SIGPIPE se o servidor fechar o socket.
        int one = 1;
        setsockopt(candidate, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        setsockopt(candidate, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
        // Buffers pequenos reduzem atraso acumulado quando a rede oscila.
        int smallBuf = 32 * 1024;
        setsockopt(candidate, SOL_SOCKET, SO_RCVBUF, &smallBuf, sizeof(smallBuf));
        setsockopt(candidate, SOL_SOCKET, SO_SNDBUF, &smallBuf, sizeof(smallBuf));

        int originalFlags = fcntl(candidate, F_GETFL, 0);
        fcntl(candidate, F_SETFL, originalFlags | O_NONBLOCK);

        int result = connect(candidate, addr->ai_addr, addr->ai_addrlen);
        BOOL ok = NO;
        if (result == 0) {
            ok = YES;
        } else if (errno == EINPROGRESS) {
            fd_set writeSet;
            fd_set errorSet;
            FD_ZERO(&writeSet);
            FD_ZERO(&errorSet);
            FD_SET(candidate, &writeSet);
            FD_SET(candidate, &errorSet);

            struct timeval timeout;
            timeout.tv_sec = 5;
            timeout.tv_usec = 0;

            int selected = select(candidate + 1, NULL, &writeSet, &errorSet, &timeout);
            if (selected > 0 && FD_ISSET(candidate, &writeSet)) {
                int socketError = 0;
                socklen_t errorLength = sizeof(socketError);
                if (getsockopt(candidate, SOL_SOCKET, SO_ERROR,
                               &socketError, &errorLength) == 0 &&
                    socketError == 0) {
                    ok = YES;
                }
            }
        }

        if (ok) {
            fcntl(candidate, F_SETFL, originalFlags);
            fd = candidate;
            break;
        }
        close(candidate);
    }
    freeaddrinfo(addresses);

    if (fd < 0) {
        return @"NÃ£o foi possÃ­vel conectar. Verifique o IP e se o modo tablet estÃ¡ ativo no Android.";
    }

    NSUInteger session;
    @synchronized(self) {
        _socketFD = fd;
        _connected = YES;
        _pendingImage = nil;
        _renderScheduled = NO;
        _sessionID++;
        session = _sessionID;
    }

    // Thread de leitura dedicada, com prioridade alta para vÃ­deo.
    dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_HIGH, 0), ^{
        [self readLoopWithSession:session];
    });

    return nil;
}

- (void)disconnect {
    @synchronized(self) {
        _sessionID++;
        _connected = NO;
        _pendingImage = nil;
        _renderScheduled = NO;
        if (_socketFD >= 0) {
            shutdown(_socketFD, SHUT_RDWR);
            close(_socketFD);
            _socketFD = -1;
        }
    }
}

- (void)purgePendingFrames {
    @synchronized(self) {
        _pendingImage = nil;
    }
}

#pragma mark - RecepÃ§Ã£o de vÃ­deo

- (BOOL)readExact:(uint8_t *)buffer length:(NSUInteger)length fd:(int)fd {
    NSUInteger total = 0;
    while (total < length) {
        ssize_t received = recv(fd, buffer + total, length - total, 0);
        if (received > 0) {
            total += (NSUInteger)received;
        } else if (received == 0) {
            return NO;
        } else {
            if (errno == EINTR) {
                continue;
            }
            return NO;
        }
    }
    return YES;
}

- (void)readLoopWithSession:(NSUInteger)session {
    for (;;) {
        // Pool por frame: libera UIImage/NSData temporÃ¡rios imediatamente.
        @autoreleasepool {
            int fd = -1;
            @synchronized(self) {
                if (_sessionID != session || _socketFD < 0) {
                    return;
                }
                fd = _socketFD;
            }

            uint32_t headerNetworkOrder = 0;
            if (![self readExact:(uint8_t *)&headerNetworkOrder
                          length:sizeof(headerNetworkOrder)
                              fd:fd]) {
                [self handleReadFailureForSession:session];
                return;
            }

            uint32_t frameSize = ntohl(headerNetworkOrder);
            if (frameSize == 0 || frameSize > kMaxFrameSize) {
                [self handleReadFailureForSession:session];
                return;
            }

            uint8_t *frameBuffer = (uint8_t *)malloc(frameSize);
            if (frameBuffer == NULL) {
                [self handleReadFailureForSession:session];
                return;
            }

            if (![self readExact:frameBuffer length:frameSize fd:fd]) {
                free(frameBuffer);
                [self handleReadFailureForSession:session];
                return;
            }

            // Sem cÃ³pia extra: o NSData passa a ser dono do buffer malloc.
            NSData *frameData = [NSData dataWithBytesNoCopy:frameBuffer
                                                     length:frameSize
                                               freeWhenDone:YES];

            // Zero-buffer: se ja chegou mais dado no socket, este frame esta atrasado.
            // Pula a decodificacao (cara no iPad 1) e vai para o proximo frame.
            BOOL skipDecode = NO;
            fd_set readSet;
            FD_ZERO(&readSet);
            FD_SET(fd, &readSet);
            struct timeval zeroTimeout;
            zeroTimeout.tv_sec = 0;
            zeroTimeout.tv_usec = 0;
            int pending = select(fd + 1, &readSet, NULL, NULL, &zeroTimeout);
            if (pending > 0 && FD_ISSET(fd, &readSet)) {
                skipDecode = YES;
            }

            if (!skipDecode) {
                UIImage *image = [UIImage imageWithData:frameData];
                if (image != nil) {
                    [self enqueueImage:image forSession:session];
                }
            }
        }
    }
}

- (void)enqueueImage:(UIImage *)image forSession:(NSUInteger)session {
    BOOL shouldSchedule = NO;
    @synchronized(self) {
        if (_sessionID != session) {
            return;
        }
        // Substitui qualquer frame ainda nÃ£o renderizado (descarta os antigos).
        _pendingImage = image;
        if (!_renderScheduled) {
            _renderScheduled = YES;
            shouldSchedule = YES;
        }
    }

    if (!shouldSchedule) {
        return;
    }

    dispatch_async(dispatch_get_main_queue(), ^{
        UIImage *toRender = nil;
        @synchronized(self) {
            if (_sessionID != session) {
                return;
            }
            toRender = _pendingImage;
            _pendingImage = nil;
            _renderScheduled = NO;
        }
        if (toRender != nil) {
            [self.delegate mirrorClient:self didReceiveImage:toRender];
        }
    });
}

- (void)handleReadFailureForSession:(NSUInteger)session {
    BOOL shouldNotify = NO;
    @synchronized(self) {
        if (_sessionID == session) {
            _connected = NO;
            _pendingImage = nil;
            _renderScheduled = NO;
            if (_socketFD >= 0) {
                shutdown(_socketFD, SHUT_RDWR);
                close(_socketFD);
                _socketFD = -1;
            }
            _sessionID++;
            shouldNotify = YES;
        }
    }

    if (shouldNotify) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self.delegate mirrorClient:self
                didDisconnectWithError:@"ConexÃ£o encerrada pelo servidor."];
        });
    }
}

#pragma mark - Envio de toques

- (void)sendTouchAction:(NSString *)action
                   slot:(NSUInteger)slot
                      x:(CGFloat)x
                      y:(CGFloat)y {
    // Coordenadas inteiras evitam problemas de separador decimal por locale.
    // Formato: "DOWN,slot,x,y\n" | "MOVE,slot,x,y\n" | "UP,slot,x,y\n".
    NSString *line = [NSString stringWithFormat:@"%@,%lu,%d,%d\n",
                      action, (unsigned long)slot,
                      (int)lroundf(x), (int)lroundf(y)];
    NSData *data = [line dataUsingEncoding:NSUTF8StringEncoding];
    if (data == nil) {
        return;
    }

    // Envia toques em fila de alta prioridade para não bloquear a thread principal (45 FPS).
    dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_HIGH, 0), ^{
        @synchronized(self) {
            if (!_connected || _socketFD < 0) {
                return;
            }
            const uint8_t *bytes = (const uint8_t *)data.bytes;
            NSUInteger length = data.length;
            NSUInteger sent = 0;
            while (sent < length) {
                ssize_t result = send(_socketFD, bytes + sent, length - sent, 0);
                if (result > 0) {
                    sent += (NSUInteger)result;
                } else if (result < 0 && errno == EINTR) {
                    continue;
                } else {
                    break;
                }
            }
        }
    });
}

@end


