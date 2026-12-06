package app.organicmaps.flight;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import androidx.annotation.NonNull;
import app.organicmaps.sdk.routing.RouteMarkData;

/**
 * The airplane entry of the route type picker. A flight is planned and followed as a straight-line (Ruler) route,
 * so this remembers that the Ruler route was picked as a flight and estimates the times the core cannot.
 */
public final class FlightRouting
{
  private static final String PREFS_NAME = "flight_mode";
  private static final String KEY_AIRPLANE_ROUTER = "airplane_router";

  // Block-to-block average of an airliner, and the time lost to taxi, climb and approach.
  private static final double CRUISE_SPEED_MPS = 230;
  private static final int GROUND_AND_MANEUVER_SECONDS = 25 * 60;
  // An arrival time extrapolated from taxi speed would be meaningless.
  private static final float MIN_AIRBORNE_SPEED_MPS = 40f;

  private FlightRouting() {}

  public static boolean isAirplaneRouter(@NonNull Context context)
  {
    return prefs(context).getBoolean(KEY_AIRPLANE_ROUTER, false);
  }

  public static void setAirplaneRouter(@NonNull Context context, boolean airplane)
  {
    prefs(context).edit().putBoolean(KEY_AIRPLANE_ROUTER, airplane).apply();
  }

  public static double getRouteLengthMeters(@NonNull RouteMarkData[] points)
  {
    final float[] result = new float[1];
    double length = 0;
    for (int i = 1; i < points.length; i++)
    {
      Location.distanceBetween(points[i - 1].mLat, points[i - 1].mLon, points[i].mLat, points[i].mLon, result);
      length += result[0];
    }
    return length;
  }

  public static int estimateFlightSeconds(double lengthMeters)
  {
    return (int) (lengthMeters / CRUISE_SPEED_MPS) + GROUND_AND_MANEUVER_SECONDS;
  }

  /**
   * The straight-line router knows no speed, so the remaining time comes from the ground speed once airborne and
   * from the typical flight profile before that.
   */
  public static int estimateRemainingSeconds(@NonNull Location location, @NonNull RouteMarkData[] points)
  {
    if (points.length == 0)
      return 0;
    final RouteMarkData destination = points[points.length - 1];
    final float[] distance = new float[1];
    Location.distanceBetween(location.getLatitude(), location.getLongitude(), destination.mLat, destination.mLon,
                             distance);
    if (location.hasSpeed() && location.getSpeed() >= MIN_AIRBORNE_SPEED_MPS)
      return Math.round(distance[0] / location.getSpeed());
    return estimateFlightSeconds(distance[0]);
  }

  @NonNull
  private static SharedPreferences prefs(@NonNull Context context)
  {
    return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
  }
}
