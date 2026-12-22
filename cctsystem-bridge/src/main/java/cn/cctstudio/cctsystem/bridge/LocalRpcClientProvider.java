package cn.cctstudio.cctsystem.bridge;

import cn.cctstudio.cctsystem.core.provider.ProviderKey;

public final class LocalRpcClientProvider {
    public static final String ID = "local-rpc-client";
    public static final ProviderKey<BridgeRpcClient> KEY = ProviderKey.of(ID, BridgeRpcClient.class);

    private LocalRpcClientProvider() {
    }
}
