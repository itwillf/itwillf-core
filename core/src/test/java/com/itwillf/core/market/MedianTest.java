package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class MedianTest {

    @Test
    void agreesWithSorting() {
        Random random = new Random(1);
        for (int count = 1; count <= 300; count++) {
            for (int different : new int[] {1, 3, 1_000_000}) {
                double[] values = random.ints(count + 5, -different, different)
                        .asDoubleStream().toArray();
                double[] sorted = Arrays.copyOf(values, count);
                Arrays.sort(sorted);

                assertEquals((sorted[(count - 1) / 2] + sorted[count / 2]) / 2, Median.of(values, count));
            }
        }
    }

    @Test
    void ofWhatIsSortedAlready() {
        for (int sign : new int[] {1, -1}) {
            double[] values = new double[1_001];
            Arrays.setAll(values, i -> sign * i);

            assertEquals(sign * 500, Median.of(values, 1_001));
        }
    }
}
