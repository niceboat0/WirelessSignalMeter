package com.craxiom.networksurvey.util;

import android.graphics.Color;

import androidx.annotation.ColorInt;

import com.craxiom.networksurvey.R;

/**
 * Utility methods for working with colors in this app.
 *
 * @since 1.6.0
 */
public class ColorUtils
{
    /**
     * The number of colors used.  The first color will be minColor and the last color will be maxColor, with n - 2
     * colors evenly spaced in between the two.
     */
    private static final int NUMBER_COLORS = 20;

    /**
     * The number of comparison values.  The number of values is one less than the number of colors, since the values
     * act as boundaries between the colors.
     */
    private static final int NUMBER_VALUES = NUMBER_COLORS - 1;

    @ColorInt
    //private static final int[] COLOR_BINS = generateRssiColors(0xFFc20606, 0xFF338a37); // Red and Green
    //private static final int[] COLOR_BINS = generateRssiColors(0xFF8a0606, 0xFF215c24); // Red and Green
    private static final int[] COLOR_BINS = generateRssiColors(0xFFb50d0d, 0xFF2d8031); // Red and Green

    /**
     * Generates NUMBER_COLORS colors between the minColor and maxColor (inclusive).
     *
     * @param minColor The color used for values below the minimum
     * @param maxColor The color used for values above the maximum
     * @return Array of NUMBER_COLORS colors
     */
    private static int[] generateRssiColors(@ColorInt int minColor, @ColorInt int maxColor)
    {
        int[] colors = new int[NUMBER_COLORS];

        float[] minHSL = new float[3];
        androidx.core.graphics.ColorUtils.colorToHSL(minColor, minHSL);

        float[] maxHSL = new float[3];
        androidx.core.graphics.ColorUtils.colorToHSL(maxColor, maxHSL);

        // Calculate the differences in the HSL components
        float deltaH = (maxHSL[0] - minHSL[0]) / NUMBER_VALUES;
        float deltaS = (maxHSL[1] - minHSL[1]) / NUMBER_VALUES;
        float deltaL = (maxHSL[2] - minHSL[2]) / NUMBER_VALUES;

        for (int i = 0; i < NUMBER_VALUES; i++)
        {
            float[] hsl = {
                    minHSL[0] + deltaH * i,
                    Math.max(0f, Math.min(1f, minHSL[1] + deltaS * i)), // Ensure the saturation stays within bounds
                    Math.max(0f, Math.min(1f, minHSL[2] + deltaL * i))  // Ensure the lightness stays within bounds
            };

            // Adjust saturation and lightness to improve the colors
            //hsl[1] = adjustSaturation(hsl[1], i);
            //hsl[2] = adjustLightness(hsl[2], i);

            colors[i] = androidx.core.graphics.ColorUtils.HSLToColor(hsl);
        }

        // Add the max color to the list (since it was not added as part of the calculation)
        colors[NUMBER_VALUES] = maxColor;

        return colors;
    }

    /**
     * Returns the color from the "bin" that aligns with the provided signal strength value. In other words, this
     * method returns a graded signal value based on the provided signal value.This signal strength value
     * is not a value in dBm, but instead is a normalized value starting at zero and ending at the provided
     * {@code maxValue}.
     *
     * @param signalStrength The normalized signal value starting at 0 and ending at {@code maxValue}.
     * @param maxValue       The maximum value.
     * @return The color that correlates to teh specified values
     */
    public static int getSignalColorForValue(int signalStrength, int maxValue)
    {
        if (signalStrength <= 0 || maxValue <= 0) return COLOR_BINS[0];

        // Divide the delta by the number of spaces between values (which is one less than the number of values)
        final double step = (double) (maxValue) / (NUMBER_VALUES - 1);
        int index = Math.min((int) ((signalStrength) / step), NUMBER_VALUES);

        if (index < 0) index = 0;

        return COLOR_BINS[index];
    }
}
