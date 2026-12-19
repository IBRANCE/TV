package android.graphics;
public class Bitmap {
  /** 源包会读这两个内部枚举（compress / inPreferredConfig）。 */
  public enum Config { ALPHA_8, RGB_565, ARGB_4444, ARGB_8888, RGBA_F16, HARDWARE }
  public enum CompressFormat { JPEG, PNG, WEBP }

  private int width, height;
  public int getWidth() { return width; }
  public int getHeight() { return height; }
  public void recycle() {}
  public boolean isRecycled() { return false; }
  public boolean compress(CompressFormat format, int quality, java.io.OutputStream stream) { return false; }
  public static Bitmap createBitmap(int width, int height, Config config) {
    Bitmap b = new Bitmap();
    b.width = width;
    b.height = height;
    return b;
  }
  public static Bitmap createScaledBitmap(Bitmap src, int dstWidth, int dstHeight, boolean filter) { return src; }
}
