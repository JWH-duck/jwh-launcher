import com.jwh.launcher.util.ModJarAudit;

import java.nio.file.Path;

/** 验证启动前 Mod jar 体检：正常目录应 PASS，损坏 jar 应被点名。 */
public final class ModJarAuditProbe {
    public static void main(String[] args) throws Exception {
        ModJarAudit.Report r = ModJarAudit.audit(Path.of(args[0]), s -> System.out.println("LOG " + s));
        System.out.println("SCANNED=" + r.scanned() + " REUSED=" + r.reused() + " BAD=" + r.bad().size());
        for (String b : r.bad()) System.out.println("BAD " + b);
        System.out.println(r.ok() ? "RESULT PASS" : "RESULT FAIL");
    }
}
