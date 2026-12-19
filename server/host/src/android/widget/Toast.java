package android.widget;
/*
 * 2026-12-14 补 cancel()：Guard 壳 payload 在 shareToken 失败路径里会调
 * Toast.cancel() 清提示，stub 缺这个方法直接 NoSuchMethodError，把
 * meow-handler 请求线程打死（companion 日志实测 11 次）。空实现即可。
 */
public class Toast {
  public static Toast makeText(android.content.Context c, CharSequence s, int d){return new Toast();}
  public void show(){}
  public void cancel(){}
}
