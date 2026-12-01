package com.craxiom.networksurvey;

import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;

import androidx.annotation.NonNull;

import timber.log.Timber;

/**
 * A GPS Listener that is registered with the Android Location Service so that we are notified of Location updates.
 * <p>
 * This code was modeled after the WiGLE Wi-Fi App GPSListener:
 * https://github.com/wiglenet/wigle-wifi-wardriving/blob/master/wiglewifiwardriving/src/main/java/net/wigle/wigleandroid/listener/GPSListener.java
 *
 * @since 0.0.1
 */
public class GpsListener implements LocationListener
{
    public static final long LOCATION_AGE_THRESHOLD_MS = 60_000L;

    private Location latestLocation;
    private Runnable gnssTimeoutCallback;

    /**
     * Adds a callback so that the the caller can check for a GNSS timeout. This will be called whenever a new location
     * is received. This works out nicely because the timeout can start counting down once we know we have a good GPS
     * fix, and then if the consumer does not receive any raw GNSS measurements in a predetermined amount of time then
     * we can assume raw GNSS measurement is not supported on this device.
     *
     * @param callbackRunnable The runnable to execute anytime a location update is received.
     * @since 0.4.0
     */
    public void addGnssTimeoutCallback(Runnable callbackRunnable)
    {
        gnssTimeoutCallback = callbackRunnable;
    }

    /**
     * Removes the GNSS timeout callback.
     */
    public void clearGnssTimeoutCallback()
    {
        gnssTimeoutCallback = null;
    }

    @Override
    public void onLocationChanged(@NonNull Location location)
    {
        updateLocation(location);
    }

    @Override
    public void onProviderEnabled(@NonNull String provider)
    {
        Timber.i("Location Provider (%s) has been enabled", provider);
    }

    @Override
    public void onProviderDisabled(@NonNull String provider)
    {
        Timber.i("Location Provider (%s) has been disabled", provider);

        if (LocationManager.GPS_PROVIDER.equals(provider)) updateLocation(null);
    }

    public synchronized Location getLatestLocation()
    {
        if (latestLocation == null) return null;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        {
            long locationTimeAge = latestLocation.getElapsedRealtimeAgeMillis();
            if (locationTimeAge > LOCATION_AGE_THRESHOLD_MS)
            {
                // Don't return stale locations as it will mess up the data
                return null;
            } else
            {
                return latestLocation;
            }
        } else
        {
            return latestLocation;
        }
    }

    /**
     * Updates the cached location with the newly provided location.
     *
     * @param newLocation The newly provided location.
     */
    private synchronized void updateLocation(Location newLocation)
    {
        latestLocation = newLocation;

        if (newLocation != null)
        {
            if (gnssTimeoutCallback != null)
            {
                gnssTimeoutCallback.run();
            }
        }
    }
}
