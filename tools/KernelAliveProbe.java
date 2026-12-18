import com.jwh.launcher.net.RelayService;

import java.lang.reflect.Method;

/** 内核存活判定的回归探针：用真实系统里的提权内核验证 tasklist 兜底是否生效。 */
public class KernelAliveProbe {
    public static void main(String[] a) throws Exception {
        Method m = RelayService.class.getDeclaredMethod("kernelAlive", int.class);
        m.setAccessible(true);
        int live = a.length > 0 ? Integer.parseInt(a[0]) : -1;
        int dead = a.length > 1 ? Integer.parseInt(a[1]) : 999999;
        boolean liveOk = live <= 0 || Boolean.TRUE.equals(m.invoke(null, live));
        boolean deadOk = Boolean.FALSE.equals(m.invoke(null, dead));
        System.out.println("live(" + live + ")=" + (live <= 0 ? "skip" : liveOk));
        System.out.println("dead(" + dead + ")=" + deadOk);
        System.out.println("RESULT " + ((liveOk && deadOk) ? "PASS" : "FAIL"));
    }
}
