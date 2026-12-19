package android.content.pm;

public class PackageManager {
  /**
   * 载荷里会 `catch (NameNotFoundException e)`；JVM 进入 catch 时要解析这个类，
   * 缺了就是 `ClassNotFoundException: PackageManager$NameNotFoundException`
   * （实测 T4Guard 的 init 卡在这里）。
   */
  public static class NameNotFoundException extends Exception {
    public NameNotFoundException() { super(); }
    public NameNotFoundException(String name) { super(name); }
  }

  public PackageInfo getPackageInfo(String p, int f) { return new PackageInfo(); }

  /**
   * Guard 载荷（BiliGuard 系）在 init 里会查 ApplicationInfo；缺这个方法
   * 会 `NoSuchMethodError`，整族站点全部 init 失败（2026-12-07 实测 7 个 Bili 站）。
   */
  public ApplicationInfo getApplicationInfo(String p, int f) { return new ApplicationInfo(); }
  public boolean hasSystemFeature(String name) { return true; }
}
