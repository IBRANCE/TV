package android.graphics;

/** 着色器桩：只用得到类型，绘制路径在本宿主不会真正执行。 */
public class Shader {
  public enum TileMode { CLAMP, REPEAT, MIRROR }
  public void setLocalMatrix(Matrix m) {}
}
