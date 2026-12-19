import com.jwh.launcher.auth.MicrosoftAuthenticator;
import com.jwh.launcher.config.LauncherConfig;

/**
 * 正版登录标识查找探针：只打印"有没有找到自建应用标识"和"设备码请求是否成功"，
 * 不打印任何应用 ID。用法：把 jar 放到 <dir>\app\ 下，凭据放到 <dir>\resources\ 下再运行，
 * 模拟"老安装 app 目录没凭据、更新后 resources 里有"的现场。
 */
public final class LoginAuthProbe {

    public static void main(String[] args) {
        LauncherConfig cfg = new LauncherConfig();
        MicrosoftAuthenticator.init(cfg);
        System.out.println("hasOwnClientId=" + MicrosoftAuthenticator.hasOwnClientId());
        System.out.println("webFlowAvailable=" + MicrosoftAuthenticator.webFlowAvailable());
        if (!MicrosoftAuthenticator.hasOwnClientId()) {
            return;
        }
        try {
            org.json.JSONObject j = MicrosoftAuthenticator.requestDeviceCode();
            String code = j.optString("user_code");
            System.out.println("deviceCode=OK codeLen=" + code.length()
                    + " uri=" + j.optString("verification_uri")
                    + " interval=" + j.optInt("interval", -1)
                    + " expiresIn=" + j.optInt("expires_in", -1));
        } catch (Exception e) {
            System.out.println("deviceCode=FAIL " + e.getMessage());
        }
    }
}
