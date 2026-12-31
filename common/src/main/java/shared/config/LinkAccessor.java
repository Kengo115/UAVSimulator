package shared.config;

import shared.item.Link;

/**
 * Link data access interface.
 * Allows shared/ classes to access link information without depending on operator/.
 * Implemented by ServerController in operator/.
 *
 * Method names are intentionally different from ServerController's static methods
 * to avoid Java's restriction on same-signature static and instance methods.
 */
public interface LinkAccessor {
    Link[][] links();
    Link link(int from, int to);
    int nodeCount();
}
