package top.kzre.krro.core;

import clojure.lang.Delay;
import clojure.lang.IFn;

@Deprecated
public final class ResourceDelay extends Delay {
    public ResourceDelay(IFn fn) {
        super(fn);
    }
}
