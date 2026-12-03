import com.jwh.launcher.ui.SkinCanvas;
import javafx.application.Platform;

/** 探针：没有皮肤贴图（pixels 为 null）时滚动模型/清披风/清预览不应抛异常。 */
public class SkinNullProbe {
    public static void main(String[] args) throws Exception {
        final Throwable[] err = new Throwable[1];
        Platform.startup(() -> {
            try {
                SkinCanvas c = new SkinCanvas(302, 300);
                c.setModelScale(0.80);
                c.clearCape();          // 旧代码在这里 NPE
                c.clearCape();
                c.render();
                c.setSlimOverride(true); // 无贴图时也应安全
                c.setSlimOverride(null);
                c.render();
                c.clearSkin();
                c.clearSkin();
                c.render();
                c.startAnimation();
                c.stopAnimation();
                c.render();
                System.out.println("NULL-SAFE-OK");
            } catch (Throwable t) {
                err[0] = t;
                t.printStackTrace();
            }
        });
        Thread.sleep(2500);
        Platform.exit();
        System.exit(err[0] == null ? 0 : 1);
    }
}
