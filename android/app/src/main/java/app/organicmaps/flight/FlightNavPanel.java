package app.organicmaps.flight;

import android.content.Context;
import android.location.Location;
import android.view.View;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.location.LocationCompatExtractor;
import java.util.ArrayDeque;
import java.util.Locale;

/**
 * The extra row of the navigation panel shown while a flight is followed: altitude, track and vertical speed
 * taken from the GPS fixes.
 */
public final class FlightNavPanel
{
  private static final double METERS_TO_FEET = 3.28084;
  private static final double MPS_TO_FPM = METERS_TO_FEET * 60;

  // GPS altitude is noisy, so the vertical speed is a slope over a window instead of a fix-to-fix difference.
  private static final long VS_WINDOW_NANOS = 12_000_000_000L;
  private static final long VS_MIN_SPAN_NANOS = 4_000_000_000L;
  private static final int VS_ROUNDING_FPM = 50;
  // Below this speed the GPS bearing is noise.
  private static final float MIN_SPEED_FOR_TRACK_MPS = 1.5f;
  // The course between two fixes this far apart is more reliable than the bearing reported by some receivers.
  private static final float MIN_DISTANCE_FOR_COURSE_M = 25f;
  private static final long MAX_COURSE_FIX_GAP_NANOS = 15_000_000_000L;

  private record AltitudeSample(long timeNanos, double altitude) {}

  @NonNull
  private final View mRoot;
  @NonNull
  private final TextView mAltitude;
  @NonNull
  private final TextView mAltitudeSecondary;
  @NonNull
  private final TextView mTrack;
  @NonNull
  private final TextView mTrackSecondary;
  @NonNull
  private final TextView mVerticalSpeed;
  @NonNull
  private final TextView mVerticalSpeedSecondary;
  @NonNull
  private final String[] mCardinals;
  @NonNull
  private final String mNoValue;

  private final ArrayDeque<AltitudeSample> mAltitudeSamples = new ArrayDeque<>();
  // The fix the course is measured from, and the last course measured.
  @Nullable
  private Location mCourseAnchor;
  @Nullable
  private Float mCourse;
  private long mCourseTimeNanos;

  public FlightNavPanel(@NonNull View root)
  {
    mRoot = root;
    mAltitude = root.findViewById(R.id.flight_altitude);
    mAltitudeSecondary = root.findViewById(R.id.flight_altitude_secondary);
    mTrack = root.findViewById(R.id.flight_track);
    mTrackSecondary = root.findViewById(R.id.flight_track_secondary);
    mVerticalSpeed = root.findViewById(R.id.flight_vs);
    mVerticalSpeedSecondary = root.findViewById(R.id.flight_vs_secondary);
    mCardinals = root.getResources().getStringArray(R.array.flight_cardinal_points);
    mNoValue = root.getContext().getString(R.string.flight_no_value);
  }

  /** Shows the row with the values of the fix, or hides it when the followed route is not a flight. */
  public void update(@Nullable Location location)
  {
    if (location == null)
    {
      mRoot.setVisibility(View.GONE);
      mAltitudeSamples.clear();
      mCourseAnchor = null;
      mCourse = null;
      return;
    }
    mRoot.setVisibility(View.VISIBLE);
    final Context context = mRoot.getContext();

    final Double altitude = getAltitude(location);
    if (altitude != null)
    {
      mAltitude.setText(integer(altitude));
      mAltitudeSecondary.setText(context.getString(R.string.flight_altitude_units, integer(altitude * METERS_TO_FEET)));
    }
    else
    {
      mAltitude.setText(mNoValue);
      mAltitudeSecondary.setText(R.string.flight_altitude);
    }

    final Float track = getTrack(location);
    if (track != null)
    {
      final int degrees = Math.round(track) % 360;
      mTrack.setText(context.getString(R.string.flight_unit_degrees, degrees));
      mTrackSecondary.setText(
          context.getString(R.string.flight_track_units, mCardinals[Math.round(degrees / 45f) % mCardinals.length]));
    }
    else
    {
      mTrack.setText(mNoValue);
      mTrackSecondary.setText(R.string.flight_track);
    }

    updateVerticalSpeed(location.getElapsedRealtimeNanos(), altitude);
  }

  @Nullable
  private static Double getAltitude(@NonNull Location location)
  {
    final LocationCompatExtractor.Altitude msl = LocationCompatExtractor.getAltitude(location);
    if (msl != null)
      return msl.altitude();
    if (location.hasAltitude() && Double.isFinite(location.getAltitude()))
      return location.getAltitude();
    return null;
  }

  @Nullable
  private Float getTrack(@NonNull Location location)
  {
    // Receivers may repeat a fix, so the anchor only moves once the position did.
    final long now = location.getElapsedRealtimeNanos();
    if (mCourseAnchor == null || now - mCourseAnchor.getElapsedRealtimeNanos() > MAX_COURSE_FIX_GAP_NANOS)
      mCourseAnchor = location;
    else if (mCourseAnchor.distanceTo(location) >= MIN_DISTANCE_FOR_COURSE_M)
    {
      mCourse = (mCourseAnchor.bearingTo(location) + 360f) % 360f;
      mCourseTimeNanos = now;
      mCourseAnchor = location;
    }
    if (mCourse != null && now - mCourseTimeNanos <= MAX_COURSE_FIX_GAP_NANOS)
      return mCourse;
    if (location.hasBearing() && location.hasSpeed() && location.getSpeed() >= MIN_SPEED_FOR_TRACK_MPS)
      return location.getBearing();
    return null;
  }

  private void updateVerticalSpeed(long timeNanos, @Nullable Double altitude)
  {
    if (altitude == null)
    {
      mAltitudeSamples.clear();
    }
    else
    {
      final AltitudeSample last = mAltitudeSamples.peekLast();
      // Fixes are expected in order; a jump back or a long gap makes the old samples useless.
      if (last != null && (timeNanos <= last.timeNanos() || timeNanos - last.timeNanos() > VS_WINDOW_NANOS))
        mAltitudeSamples.clear();
      mAltitudeSamples.addLast(new AltitudeSample(timeNanos, altitude));
      while (mAltitudeSamples.size() > 2 && timeNanos - mAltitudeSamples.peekFirst().timeNanos() > VS_WINDOW_NANOS)
        mAltitudeSamples.removeFirst();
    }

    final AltitudeSample first = mAltitudeSamples.peekFirst();
    if (altitude == null || first == null || timeNanos - first.timeNanos() < VS_MIN_SPAN_NANOS)
    {
      mVerticalSpeed.setText(mNoValue);
      mVerticalSpeedSecondary.setText(R.string.flight_vertical_speed);
      return;
    }

    final double metersPerSecond = (altitude - first.altitude()) / ((timeNanos - first.timeNanos()) / 1e9);
    final long feetPerMinute = Math.round(metersPerSecond * MPS_TO_FPM / VS_ROUNDING_FPM) * VS_ROUNDING_FPM;
    final String arrow = feetPerMinute > 0 ? "↑ " : feetPerMinute < 0 ? "↓ " : "";
    mVerticalSpeed.setText(arrow + String.format(Locale.getDefault(), "%.1f", Math.abs(metersPerSecond)));
    mVerticalSpeedSecondary.setText(
        mRoot.getContext().getString(R.string.flight_vertical_speed_units, integer(Math.abs(feetPerMinute))));
  }

  @NonNull
  private static String integer(double value)
  {
    return String.format(Locale.getDefault(), "%,d", Math.round(value));
  }
}
