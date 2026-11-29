package com.studyroom;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 설계 규칙을 소스의 import로 검사한다.
 *  1. 호출은 위에서 아래로만: Control은 Boundary·Device를, Device는 Boundary를 import하지 않는다
 *  2. 다른 구역은 인터페이스로만: Control 구역의 구현은 다른 구역의 구현 패키지를 import하지 않는다
 *  3. 인터페이스(api) 패키지는 다른 것에 기대지 않는다: domain과 자기 api만 본다
 *  4. Boundary는 Control의 api만 본다 (Device를 직접 보지 않는다)
 *  5. 기억하는 데이터는 Device에만: Control 구현은 업무 데이터를 컬렉션 필드로 들고 있지 않는다
 *  6. 예약 상태 변경은 필요한 역할만: 배정은 IAllocationOutcome, 입실 처리는 IAttendance, 취소는 IReservationCommands.
 *     전체 창구(IReservationLifecycle)는 구현과 조립 코드만 쓴다
 *  7. 구역은 기능 단위다: Device의 어댑터는 같은 이름 구역의 포트만 구현한다(device.credit → control.credit.api)
 *  8. 구역 사이 의존은 한 방향: 구역끼리 순환하지 않는다. 자리 캐시 표시는 예약 구역만, 다른 구역은 읽기(ISlotAvailability)만
 */
public class ArchitectureRulesTest {
    private static final String BASE = "com.studyroom.";
    private static final Pattern IMPORT = Pattern.compile("^import (?:static )?(com\\.studyroom\\.[\\w.]+?)\\.[A-Z]\\w*(?:\\.\\w+|\\.\\*)?;", Pattern.MULTILINE);
    private static final Pattern WILDCARD = Pattern.compile("^import (com\\.studyroom\\.[\\w.]+)\\.\\*;", Pattern.MULTILINE);
    private static final Pattern PACKAGE = Pattern.compile("^package ([\\w.]+);", Pattern.MULTILINE);

    private record Dep(String file, String fromPkg, String toPkg) {
    }

    private static List<Dep> dependencies() throws IOException {
        Path root = Stream.of("src/main/java", "core/src/main/java").map(Path::of)
                .filter(Files::isDirectory).findFirst().orElseThrow();
        List<Dep> deps = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                Matcher pm = PACKAGE.matcher(src);
                if (!pm.find()) continue;
                String from = pm.group(1);
                for (Pattern p : List.of(IMPORT, WILDCARD)) {
                    Matcher m = p.matcher(src);
                    while (m.find()) deps.add(new Dep(f.getFileName().toString(), from, m.group(1)));
                }
            }
        }
        return deps;
    }

    private static boolean in(String pkg, String layer) {
        return pkg.equals(BASE + layer) || pkg.startsWith(BASE + layer + ".");
    }

    private static String zoneOf(String pkg) {
        String rest = pkg.substring((BASE + "control.").length());
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    @Test
    public void layersOnlyCallDownward() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Dep d : dependencies()) {
            if (in(d.fromPkg(), "control") && (in(d.toPkg(), "boundary") || in(d.toPkg(), "device"))) violations.add(d.toString());
            if (in(d.fromPkg(), "device") && in(d.toPkg(), "boundary")) violations.add(d.toString());
            if (in(d.fromPkg(), "domain") && !in(d.toPkg(), "domain")) violations.add(d.toString());
        }
        assertTrue(violations.toString(), violations.isEmpty());
    }

    @Test
    public void zonesSeeEachOtherOnlyThroughInterfaces() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Dep d : dependencies()) {
            if (!in(d.fromPkg(), "control") || !in(d.toPkg(), "control")) continue;
            boolean otherZone = !zoneOf(d.fromPkg()).equals(zoneOf(d.toPkg()));
            if (otherZone && !d.toPkg().endsWith(".api")) violations.add(d.toString());
        }
        assertTrue(violations.toString(), violations.isEmpty());
    }

    @Test
    public void interfacePackagesDependOnlyOnDomainAndThemselves() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Dep d : dependencies()) {
            if (!d.fromPkg().endsWith(".api")) continue;
            if (!in(d.toPkg(), "domain") && !d.toPkg().equals(d.fromPkg())) violations.add(d.toString());
        }
        assertTrue(violations.toString(), violations.isEmpty());
    }

    @Test
    public void boundaryAndDeviceSeeControlOnlyThroughInterfaces() throws IOException {
        List<String> violations = new ArrayList<>();
        boolean sawAny = false;
        for (Dep d : dependencies()) {
            sawAny = true;
            boolean outer = in(d.fromPkg(), "boundary") || in(d.fromPkg(), "device");
            if (outer && in(d.toPkg(), "control") && !d.toPkg().endsWith(".api")) violations.add(d.toString());
            if (in(d.fromPkg(), "boundary") && in(d.toPkg(), "device")) violations.add(d.toString());
        }
        assertTrue("소스를 읽지 못했다", sawAny);
        assertFalse(violations.toString(), !violations.isEmpty());
    }

    /** 업무 데이터가 아닌 것만 예외로 둔다. 새 예외를 넣으려면 이유를 같이 적는다. */
    private static final java.util.Set<String> ALLOWED_CONTROL_FIELDS = java.util.Set.of(
            "PolicyRegistry.policies",       // 시작할 때 등록하는 정책 목록(설정값)
            "AllocationProcessor.threads");  // 워커 스레드 핸들

    private static final Pattern COLLECTION_FIELD = Pattern.compile(
            "^\\s*private (?:final )?(?:static )?[\\w<>, ?]*(?:Map|Set|List|Queue|Deque)<[^;{(]*?>\\s+(\\w+)\\s*=\\s*new",
            Pattern.MULTILINE);

    @Test
    public void controlKeepsNoDataInCollectionFields() throws IOException {
        Path root = Stream.of("src/main/java/com/studyroom/control", "core/src/main/java/com/studyroom/control").map(Path::of)
                .filter(Files::isDirectory).findFirst().orElseThrow();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && !p.toString().contains("/api/")).toList()) {
                String cls = f.getFileName().toString().replace(".java", "");
                Matcher m = COLLECTION_FIELD.matcher(Files.readString(f));
                while (m.find()) {
                    String field = cls + "." + m.group(1);
                    if (!ALLOWED_CONTROL_FIELDS.contains(field)) violations.add(field);
                }
            }
        }
        assertTrue("Control이 데이터를 직접 들고 있다(Device 저장소로 옮길 것): " + violations, violations.isEmpty());
    }

    /** 역할 인터페이스마다 쓸 수 있는 패키지. 예약 구역(구현 쪽)과 조립 코드(com.studyroom)는 모두 쓸 수 있다. */
    private static final java.util.Map<String, List<String>> ROLE_USERS = java.util.Map.of(
            "IAllocationOutcome", List.of("control.allocation"),
            "IAttendance", List.of(),
            "IReservationCommands", List.of("boundary", "control.policy"),
            "IReservationLifecycle", List.of(),
            "ISlotStatus", List.of("device.reservation"));

    private static final Pattern COMMENT = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);

    @Test
    public void reservationStateIsChangedOnlyThroughTheNeededRole() throws IOException {
        Path root = Stream.of("src/main/java", "core/src/main/java").map(Path::of)
                .filter(Files::isDirectory).findFirst().orElseThrow();
        List<String> violations = new ArrayList<>();
        boolean sawRole = false;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                Matcher pm = PACKAGE.matcher(src);
                if (!pm.find()) continue;
                String pkg = pm.group(1);
                if (pkg.equals(BASE.substring(0, BASE.length() - 1)) || in(pkg, "control.reservation")) continue;
                String code = COMMENT.matcher(src).replaceAll("");
                for (var role : ROLE_USERS.entrySet()) {
                    if (!Pattern.compile("\\b" + role.getKey() + "\\b").matcher(code).find()) continue;
                    sawRole = true;
                    if (role.getValue().stream().noneMatch(layer -> in(pkg, layer))) {
                        violations.add(f.getFileName() + " uses " + role.getKey());
                    }
                }
            }
        }
        assertTrue("역할 인터페이스를 쓰는 곳을 찾지 못했다", sawRole);
        assertTrue("필요한 역할만 받을 것: " + violations, violations.isEmpty());
    }

    @Test
    public void deviceAdaptersServeTheirOwnZone() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Dep d : dependencies()) {
            if (!in(d.fromPkg(), "device") || !in(d.toPkg(), "control")) continue;
            String deviceZone = d.fromPkg().substring((BASE + "device.").length()).split("\\.")[0];
            if (!zoneOf(d.toPkg()).equals(deviceZone)) violations.add(d.toString());
        }
        assertTrue("어댑터가 다른 구역의 포트를 본다: " + violations, violations.isEmpty());
    }

    @Test
    public void zonesDependOnEachOtherInOneDirection() throws IOException {
        java.util.Map<String, java.util.Set<String>> graph = new java.util.TreeMap<>();
        for (Dep d : dependencies()) {
            if (!in(d.fromPkg(), "control") || !in(d.toPkg(), "control")) continue;
            String from = zoneOf(d.fromPkg()), to = zoneOf(d.toPkg());
            if (!from.equals(to)) graph.computeIfAbsent(from, k -> new java.util.TreeSet<>()).add(to);
        }
        assertTrue("구역 의존을 읽지 못했다", !graph.isEmpty());
        List<String> cycles = new ArrayList<>();
        for (String start : graph.keySet()) findCycle(graph, start, start, new ArrayList<>(List.of(start)), cycles);
        assertTrue("구역이 서로 의존한다: " + cycles, cycles.isEmpty());
    }

    private static void findCycle(java.util.Map<String, java.util.Set<String>> graph, String start, String at,
                                  List<String> path, List<String> cycles) {
        for (String next : graph.getOrDefault(at, java.util.Set.of())) {
            if (next.equals(start)) {
                cycles.add(String.join(" → ", path) + " → " + start);
            } else if (!path.contains(next) && next.compareTo(start) > 0) {
                path.add(next);
                findCycle(graph, start, next, path, cycles);
                path.remove(path.size() - 1);
            }
        }
    }
}
