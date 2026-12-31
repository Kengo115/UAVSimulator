package shared.config;

import shared.item.Link;

/**
 * LinkAccessor implementation for worker processes where Link[][] is not available.
 * All methods return null/0 safely. Used by network-manager containers that don't
 * have the full topology loaded in memory.
 */
public class NullLinkAccessor implements LinkAccessor {

    @Override
    public Link[][] links() {
        return null;
    }

    @Override
    public Link link(int from, int to) {
        return null;
    }

    @Override
    public int nodeCount() {
        return 0;
    }
}
