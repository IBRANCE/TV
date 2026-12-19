package android.util;

public class TypedValue {
  public static final int COMPLEX_UNIT_PX = 0, COMPLEX_UNIT_DIP = 1, COMPLEX_UNIT_SP = 2;
  public static int COMPLEX_UNIT_GET(int value) { return 0; }
  public static float COMPLEX_UNIT_GET_VALUE(int value) { return 0; }
  public static float applyDimension(int unit, float value, android.util.DisplayMetrics metrics) { return value; }
}
