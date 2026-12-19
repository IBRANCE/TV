package android.widget;

/**
 * JVM 宿主的最小 Button 桩。
 *
 * <p>实测：饭太硬仓的 Guard 载荷里 27 处引用 android/widget/Button（弹窗里的
 * "确定/取消"按钮），缺这个类时 WoGGGuard 直接
 * `NoClassDefFoundError: android/widget/Button`，整个站点恒空。
 * 继承 TextView 是照着 Android 的真实层级（Button extends TextView）来的，
 * 这样载荷里对 TextView 方法的调用也能落到同一份桩上。
 */
public class Button extends TextView {
    public Button() {
        super();
    }

    public Button(android.content.Context c) {
        super(c);
    }
}
