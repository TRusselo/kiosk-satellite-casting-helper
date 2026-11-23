// SPDX-License-Identifier: MIT
package casthelper.lounge;

import java.util.Map;

/** One message from the sender service: its id (AID), name and arguments. */
public final class LoungeMessage {
    public final long id;
    public final String name;
    public final Map<String, Object> args;

    public LoungeMessage(long id, String name, Map<String, Object> args) {
        this.id = id; this.name = name; this.args = args;
    }

    @Override public String toString() { return id + ":" + name + args; }
}
