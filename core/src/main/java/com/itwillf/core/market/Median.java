package com.itwillf.core.market;

/** The middle of some numbers, without sorting all of them. */
public final class Median {

    private Median() {
    }

    /** Of the first {@code count} values, at least one and none of them NaN. Changes their order. */
    public static double of(double[] values, int count) {
        int middle = count / 2;
        double upper = select(values, count, middle);
        if (count % 2 == 1) {
            return upper;
        }
        double lower = values[0];
        for (int i = 1; i < middle; i++) {
            lower = Math.max(lower, values[i]);
        }
        return (lower + upper) / 2;
    }

    /** Moves the value that belongs at {@code index} there, and no greater one before it. */
    private static double select(double[] values, int count, int index) {
        int from = 0;
        int to = count - 1;
        while (from < to) {
            double pivot = values[from + to >>> 1];
            int low = from;
            int high = to;
            while (low <= high) {
                while (values[low] < pivot) {
                    low++;
                }
                while (values[high] > pivot) {
                    high--;
                }
                if (low <= high) {
                    double swapped = values[low];
                    values[low++] = values[high];
                    values[high--] = swapped;
                }
            }
            if (index <= high) {
                to = high;
            } else if (index >= low) {
                from = low;
            } else {
                break;
            }
        }
        return values[index];
    }
}
