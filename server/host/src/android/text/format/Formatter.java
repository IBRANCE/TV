package android.text.format;

public class Formatter {
  public static String formatFileSize(android.content.Context context, long number) { return String.valueOf(number) + " B"; }
  public static String formatShortFileSize(android.content.Context context, long number) { return formatFileSize(context, number); }
}
