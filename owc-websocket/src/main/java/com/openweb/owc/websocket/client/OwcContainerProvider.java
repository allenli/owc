package com.openweb.owc.websocket.client;

import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;

/**
 * OWC {@link ContainerProvider} (registered via
 * {@code META-INF/services/jakarta.websocket.ContainerProvider}). Returns the single
 * {@link WsClientContainer} instance per class loader / VM, as required by WSC-2.2.3 and
 * {@code spec/application/containers}.
 */
public final class OwcContainerProvider extends ContainerProvider {

    private static volatile WsClientContainer container;

    @Override
    protected WebSocketContainer getContainer() {
        WsClientContainer current = container;
        if (current == null) {
            synchronized (OwcContainerProvider.class) {
                current = container;
                if (current == null) {
                    current = new WsClientContainer();
                    container = current;
                }
            }
        }
        return current;
    }
}
