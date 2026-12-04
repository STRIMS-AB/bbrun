package org.bbrun.json;

import java.util.LinkedHashMap;

/** An object read from JSON: a map in the document's order whose text is its compact JSON. */
final class JsonMap extends LinkedHashMap<String, Object> {

    @Override
    public String toString() {
        return Writer.write(this, false);
    }
}
