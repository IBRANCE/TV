package android.content.pm;

/** JVM 宿主的签名桩：载荷只读取/判空，不参与真正的 APK 校验。 */
public class Signature {
    private final String value;

    public Signature(String value) {
        this.value = value;
    }

    public byte[] toByteArray() {
        return value == null ? new byte[0] : value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return value == null ? "" : value;
    }
}
