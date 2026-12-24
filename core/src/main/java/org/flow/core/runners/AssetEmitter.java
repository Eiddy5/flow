package org.flow.core.runners;

import java.util.List;

public interface AssetEmitter {
    void emit(AssetEmit assetEmit);

    List<AssetEmit> emitted();
}
