package org.example.beamsearch.common;

/** One physical copy of a group block, expressed in the original input units. */
public record PhysicalWorkpiece(String id, double areaMm2, double lengthMm, double widthMm, boolean swapped) {
    public PhysicalWorkpiece {
        if (!Double.isFinite(areaMm2) || areaMm2 <= 0.0) {
            throw new IllegalArgumentException("Invalid workpiece area for " + id);
        }
    }
}
