package com.jwh.launcher.download;

import com.jwh.launcher.util.Http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

/**
 * 房间环境「查不到 Mod」兜底的自检：直接打真实网络，验证三件事。
 *
 * <ol>
 *   <li>文件名 → 项目 slug 的候选是否合理；</li>
 *   <li>拿真实 Mod 的「文件名 + 大小」去解析，能不能找回同一个文件（大小要对得上）；</li>
 *   <li>解析出的地址真的能下下来、是完整 jar（SHA-1 与 ZIP 结构都验）。</li>
 * </ol>
 *
 * <p>只读网络、只写临时文件，不碰任何实例目录。</p>
 */
public final class SelfCheck {

    private static int pass;
    private static int fail;

    private record Case(String name, long size, String mc, String loader, String hint, boolean expectHit) {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 1. 文件名 → slug 候选 ===");
        slugs("sodium-fabric-0.6.13+mc1.21.1.jar");
        slugs("jei-1.21.1-neoforge-19.76.1.484.jar");
        slugs("appleskin-forge-mc1.20.1-2.5.1.jar");
        slugs("ClothConfig-0.1.0.4.jar");
        slugs("xaerominimap-forge-1.21.11-26.6.2.jar");
        slugs("fabric-api-0.141.7-1.21.11.jar");
        check("slug: sodium-fabric → sodium 在候选里",
                ModWebFallback.slugCandidates("sodium-fabric-0.6.13+mc1.21.1.jar").contains("sodium"));
        check("slug: fabric-api 保留连字符",
                ModWebFallback.slugCandidates("fabric-api-0.141.7-1.21.11.jar").contains("fabric-api"));

        System.out.println();
        System.out.println("=== 2. 真实文件名 + 大小 → 找回同一个文件 ===");
        List<Case> cases = new ArrayList<>();
        cases.add(new Case("sodium-fabric-0.8.15-mc1.21.1.jar", 1578370, "1.21.1", "FABRIC", "", true));
        cases.add(new Case("jei-1.21.1-neoforge-19.76.1.484.jar", 7104181, "1.21.1", "NEOFORGE", "", true));
        cases.add(new Case("appleskin-neoforge-mc1.21-3.0.9.jar", 75804, "1.21", "NEOFORGE", "", true));
        cases.add(new Case("create-1.21.1-6.0.10.jar", 19123767, "1.21.1", "FORGE", "", true));
        cases.add(new Case("journeymap-neoforge-1.21.1-6.0.11.jar", 4343288, "1.21.1", "NEOFORGE", "", true));
        cases.add(new Case("modmenu-17.1.0-beta.2.jar", 957629, "1.21.11", "FABRIC", "", true));
        cases.add(new Case("fabric-api-0.141.7-1.21.11.jar", 2426111, "1.21.11", "FABRIC", "", true));
        cases.add(new Case("geckolib-neoforge-1.21.11-5.4.7.jar", 789717, "1.21.11", "NEOFORGE", "", true));
        // 只有 jar 里的 mod id 能救回来的两个（slug 与文件名不同）
        cases.add(new Case("ClothConfig-0.1.0.4.jar", 87787, "", "", "cloth-config", true));
        cases.add(new Case("xaerominimap-forge-1.21.11-26.6.2.jar", 2164571, "1.21.11", "FORGE", "xaeros_minimap", true));
        // 反向：编出来的 Mod 必须老实说不认识
        cases.add(new Case("jwh-made-up-mod-1900-1.0.0.jar", 12345, "1.21.1", "FABRIC", "", false));

        Path tmp = Files.createTempDirectory("jwh-selfcheck-");
        Path firstJar = null;
        for (Case c : cases) {
            long t0 = System.currentTimeMillis();
            ModWebFallback.Hit hit = ModWebFallback.resolve(c.name(), c.size(), c.mc(), c.loader(),
                    c.hint(), 20_000L);
            long spent = System.currentTimeMillis() - t0;
            if (!c.expectHit()) {
                check("负例 " + c.name() + " 应查不到", hit == null, hit == null ? "null" : hit.url());
                continue;
            }
            if (hit == null) {
                check("命中 " + c.name(), false, "解析返回 null（耗时 " + spent + "ms）");
                continue;
            }
            long remote = Http.contentLength(hit.url());
            boolean sizeOk = remote <= 0 || remote == c.size();
            check("命中 " + c.name() + " → " + hit.source() + " 大小一致",
                    sizeOk, "remote=" + remote + " expect=" + c.size() + " url=" + hit.url()
                            + " (" + spent + "ms)");
            if (firstJar == null && c.size() < 400_000) firstJar = download(hit, tmp);
        }

        if (firstJar != null) {
            System.out.println();
            System.out.println("=== 3. 真下载一个，验 SHA-1 与 ZIP 结构 ===");
            long size = Files.size(firstJar);
            String sha1 = com.jwh.launcher.util.RoomEnv.sha1Hex(firstJar);
            check("下载产物大小 = " + size, size > 0);
            check("SHA-1 是 40 位（房客端就是拿它跟清单对）", sha1 != null && sha1.length() == 40, sha1);
            try (ZipFile z = new ZipFile(firstJar.toFile())) {
                check("ZIP 结构良好，条目数 = " + z.size(), z.size() > 0);
            }

            System.out.println();
            System.out.println("=== 4. 走房客端真实入口 RoomEnvInstaller.fromSource ===");
            String name = firstJar.getFileName().toString();
            // 4a 清单里没有地址（只有 name/size/sha1）→ 必须自动去内容站找回来
            com.jwh.launcher.util.RoomEnv.ModFile noUrl = new com.jwh.launcher.util.RoomEnv.ModFile(
                    name, size, sha1, "", "", "");
            Path dstA = tmp.resolve("install-a").resolve(name);
            Files.createDirectories(dstA.getParent());
            long t0 = System.currentTimeMillis();
            boolean okA = RoomEnvInstaller.fromSource(noUrl, dstA, null, () -> false, "1.21.1", "NEOFORGE");
            check("清单无地址 → 自动抓取成功", okA && Files.exists(dstA)
                    && sha1.equals(com.jwh.launcher.util.RoomEnv.sha1Hex(dstA)),
                    (System.currentTimeMillis() - t0) + "ms");

            // 4b 清单里带一个已经失效的地址（模拟旧房间 / 挂掉的 CDN）→ 仍要能救回来
            com.jwh.launcher.util.RoomEnv.ModFile badUrl = new com.jwh.launcher.util.RoomEnv.ModFile(
                    name, size, sha1, "", "", "https://edge.forgecdn.net/files/0/0/" + name);
            Path dstB = tmp.resolve("install-b").resolve(name);
            Files.createDirectories(dstB.getParent());
            t0 = System.currentTimeMillis();
            boolean okB = RoomEnvInstaller.fromSource(badUrl, dstB, null, () -> false, "1.21.1", "NEOFORGE");
            check("清单地址失效 → 回退内容站抓取成功", okB && Files.exists(dstB)
                    && sha1.equals(com.jwh.launcher.util.RoomEnv.sha1Hex(dstB)),
                    (System.currentTimeMillis() - t0) + "ms");

            // 4c 哈希对不上的「同文件名不同字节」不许落盘（这是防装错版本的最后一道闸）
            com.jwh.launcher.util.RoomEnv.ModFile wrongHash = new com.jwh.launcher.util.RoomEnv.ModFile(
                    name, size, "0000000000000000000000000000000000000000", "", "", "");
            Path dstC = tmp.resolve("install-c").resolve(name);
            Files.createDirectories(dstC.getParent());
            boolean okC = RoomEnvInstaller.fromSource(wrongHash, dstC, null, () -> false, "1.21.1", "NEOFORGE");
            check("哈希不符的文件被拒绝落盘", !okC && !Files.exists(dstC));
        }

        System.out.println();
        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        System.out.println("TMP=" + tmp);
        if (fail > 0) System.exit(1);
    }

    private static Path download(ModWebFallback.Hit hit, Path dir) {
        try {
            Path dst = dir.resolve(hit.fileName() == null || hit.fileName().isBlank()
                    ? "probe.jar" : hit.fileName());
            boolean ok = Http.download(hit.url(), dst);
            check("Http.download 成功", ok, hit.url());
            return ok ? dst : null;
        } catch (Exception e) {
            check("Http.download 成功", false, e.toString());
            return null;
        }
    }

    private static void slugs(String fileName) {
        System.out.println("  " + fileName + " → " + ModWebFallback.slugCandidates(fileName)
                + " | 搜索词=" + ModWebFallback.coreName(fileName));
    }

    private static void check(String what, boolean ok) {
        check(what, ok, "");
    }

    private static void check(String what, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  [OK]   " + what + (detail.isBlank() ? "" : "  (" + detail + ")"));
        } else {
            fail++;
            System.out.println("  [FAIL] " + what + (detail.isBlank() ? "" : "  (" + detail + ")"));
        }
    }
}
