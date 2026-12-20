package core.util;

import java.util.Arrays;
import java.util.Objects;

public class ArrayUtils {

    public static int findFreeCell(Object[] array) {
        if (array != null) {
            for (int i = 0; i < array.length; i++) {
                if (array[i] == null) {
                    return i;
                }
            }
        }
        return -1; // not found or null
    }
}
