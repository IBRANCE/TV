package android.graphics;

public class Paint {
  public enum Style { FILL, STROKE, FILL_AND_STROKE }
  public enum Cap { BUTT, ROUND, SQUARE }
  public enum Join { MITER, ROUND, BEVEL }
  public enum Align { LEFT, CENTER, RIGHT }
  public static class FontMetrics { public float ascent, descent, top, bottom; }
  public Paint() {}
  public Paint(int flags) {}
  public void setColor(int c) {}
  public void setStrokeWidth(float w) {}
  public void setStyle(Style s) {}
  public void setStrokeCap(Cap c) {}
  public void setStrokeJoin(Join j) {}
  public void setTextSize(float s) {}
  public float getTextSize() { return 0; }
  public void setTextAlign(Align a) {}
  public void setAntiAlias(boolean b) {}
  public void setShader(Shader s) {}
  public FontMetrics getFontMetrics() { return new FontMetrics(); }
  public float measureText(String s) { return 0; }
}
