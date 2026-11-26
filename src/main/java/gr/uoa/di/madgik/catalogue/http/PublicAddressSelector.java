/*
 * Copyright 2021-2026 OpenAIRE AMKE
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package gr.uoa.di.madgik.catalogue.http;

import reactor.netty.transport.ClientTransport;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;

/**
 * Refuses a connection unless every address its host resolved to is public. Reactor Netty applies it to the
 * addresses it is about to connect to, both after a DNS lookup and for IP literals, so the addresses checked
 * are the addresses used.
 *
 * <p>A single instance is shared: Reactor Netty keys connection pools on the selector's identity.
 */
final class PublicAddressSelector implements ClientTransport.ResolvedAddressSelector<Object> {

    static final PublicAddressSelector INSTANCE = new PublicAddressSelector();

    private PublicAddressSelector() {
    }

    @Override
    public List<? extends SocketAddress> apply(Object config, List<? extends SocketAddress> addresses) {
        for (SocketAddress address : addresses) {
            if (!(address instanceof InetSocketAddress inet)
                    || inet.getAddress() == null
                    || !PublicAddressGuard.isPublic(inet.getAddress())) {
                // The resolved address is left out so internal DNS answers aren't disclosed to the caller.
                throw new BlockedUrlException("URL points to a non-public address");
            }
        }
        return addresses;
    }
}
