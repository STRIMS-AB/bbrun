package org.bbrun.json;

import java.util.ArrayList;

/** An array read from JSON: a list whose text is its compact JSON. */
final class JsonList extends ArrayList<Object> {

    @Override
    public String toString() {
        return Writer.write(this, false);
    }
}
