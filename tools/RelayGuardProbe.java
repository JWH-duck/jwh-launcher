import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 联机内核「代次守卫」回归探针。
 *
 * <p>复现 2026-12-19 03:12~03:15 那次连续三次「联机内核意外退出」：
 * 旧房间的工作线程在新房间建好之后醒来，仍然按自己的旧网去判活、拉内核，
 * 把新内核杀掉了。修复后代次不对的线程必须：
 * 1) 已被判定为非当前代次；
 * 2) 不能把还活着的内核判死；
 * 3) 不能改写 pid、不能把房间掀掉。</p>
 */
public final class RelayGuardProbe {

    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("com.jwh.launcher.net.RelayService");

        Method newEpoch = c.getDeclaredMethod("newEpoch");
        newEpoch.setAccessible(true);
        Method current = c.getDeclaredMethod("current", long.class);
        current.setAccessible(true);
        Method kernelGone = c.getDeclaredMethod("kernelGone", int.class);
        kernelGone.setAccessible(true);
        Method markLost = c.getDeclaredMethod("markKernelLost",
                long.class, String.class, String.class, int.class);
        markLost.setAccessible(true);
        Field pidField = c.getDeclaredField("pid");
        pidField.setAccessible(true);
        Field stateField = c.getDeclaredField("current");
        stateField.setAccessible(true);

        long oldGen = (long) newEpoch.invoke(null);
        long liveGen = (long) newEpoch.invoke(null);

        check(!(boolean) current.invoke(null, oldGen), "旧代次已被吊销");
        check((boolean) current.invoke(null, liveGen), "新代次有效");

        int me = (int) ProcessHandle.current().pid();
        check(!(boolean) kernelGone.invoke(null, me), "活着的内核不会被判死");
        long t0 = System.currentTimeMillis();
        check((boolean) kernelGone.invoke(null, 0x7FFF_FFF0), "真的没了的内核判死");
        long wait = System.currentTimeMillis() - t0;
        check(wait >= 600, "判死前做了二次确认（等了 " + wait + "ms）");

        pidField.setInt(null, me);
        Object before = stateField.get(null);
        markLost.invoke(null, oldGen, "U/TEST-TEST-AAAA-BBBB", "", me);
        check(stateField.get(null) == before, "旧线程掀不掉新房间的状态");
        check(pidField.getInt(null) == me, "旧线程改不掉新内核的 pid");

        markLost.invoke(null, liveGen, "U/TEST-TEST-AAAA-BBBB", "", me);
        check(pidField.getInt(null) == -1, "当前代的线程才会清场");
        Object st = stateField.get(null);
        String kind = (String) st.getClass().getField("kind").get(st);
        check("error".equals(kind), "当前代内核真没了才报错");

        System.out.println(failed == 0 ? "RESULT PASS" : "RESULT FAIL (" + failed + ")");
        if (failed != 0) System.exit(1);
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + what);
        if (!ok) failed++;
    }
}
