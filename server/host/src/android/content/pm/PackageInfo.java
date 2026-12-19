package android.content.pm;
public class PackageInfo {
  public String packageName="", versionName="1.0";
  public int versionCode=1;
  /** InitOrigin 读取它做签名校验；JVM 上只要非空即可。 */
  public Signature[] signatures = new Signature[]{new Signature("meow-pc-stub")};
}
