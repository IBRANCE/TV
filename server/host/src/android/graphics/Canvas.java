package android.graphics;

public class Canvas {
  public Canvas(Bitmap bitmap) {}
  public Canvas() {}
  public void drawRect(Rect r, Paint p) {}
  public void drawRect(RectF r, Paint p) {}
  public void drawBitmap(Bitmap b, float left, float top, Paint p) {}
  public void drawText(String text, float x, float y, Paint p) {}
  public void drawColor(int color) {}
  public int save() { return 0; }
  public void restore() {}
}
