public class TestBootGuard {
    public static void main(String[] args) throws Exception {
        com.jwh.launcher.util.BootGuard.install();
        com.jwh.launcher.util.BootGuard.fatal("测试强制失败", new RuntimeException("boom-for-test"));
        Thread.sleep(1200);
    }
}
