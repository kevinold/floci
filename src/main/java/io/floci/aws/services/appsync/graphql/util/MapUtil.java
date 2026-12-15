package io.floci.aws.services.appsync.graphql.util;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MapUtil {

    public Map<String, Object> copyAndRetainAllKeys(Map<String, Object> map, List<?> keys) {
        Map<String, Object> copy = copy(map);
        if (keys != null) {
            copy.keySet().retainAll(new HashSet<>(keys));
        }
        return copy;
    }

    public Map<String, Object> copyAndRemoveAllKeys(Map<String, Object> map, List<?> keys) {
        Map<String, Object> copy = copy(map);
        if (keys != null) {
            copy.keySet().removeAll(new HashSet<>(keys));
        }
        return copy;
    }

    private static Map<String, Object> copy(Map<String, Object> map) {
        return map != null ? new LinkedHashMap<>(map) : new LinkedHashMap<>();
    }
}
