package io.github.heartfire.policytong.policy.skill;

import io.github.heartfire.policytong.policy.agent.AgentTool;
import io.github.heartfire.policytong.policy.agent.ToolRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Skill 注册表：启动时解析元数据并校验，命中后按需加载正文与参考资源。
 * 加载路径通过 skills/index.txt 显式声明，兼容 fat jar，不依赖运行时目录扫描。
 */
@Component
public final class SkillRegistry {
    private static final String INDEX_PATH = "index.txt";
    private static final Pattern SKILL_ID = Pattern.compile("[a-z0-9-]{1,64}");
    private static final Pattern VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?");
    private static final Pattern PROFILE_KEY = Pattern.compile("[a-z0-9-]{1,32}");
    private static final Pattern INTENT_LABEL = Pattern.compile("[a-z0-9_-]{1,40}");
    private static final Set<String> TOP_LEVEL_KEYS = Set.of(
            "id", "version", "name", "title", "description", "when_to_use", "modes", "priority", "trigger", "resources", "tools");
    private static final Set<String> TRIGGER_KEYS = Set.of("region", "intent", "writing_type");
    private static final Set<String> RESOURCE_KEYS = Set.of("instructions", "by_writing_type", "regions");
    private static final int MAX_DESCRIPTION_CHARS = 500;
    private static final int MAX_WHEN_TO_USE_CHARS = 500;
    private static final int MAX_BODY_CHARS = 12_000;

    /** 资源读取抽象：生产走 classpath，测试可注入内存实现。 */
    interface SkillSource {
        String index();

        String read(String path);
    }

    private static final class ClasspathSkillSource implements SkillSource {
        private static final String ROOT = "/skills/";

        @Override
        public String index() {
            String value = read(INDEX_PATH);
            if (value == null) throw new IllegalStateException("未找到 Skill 索引：" + ROOT + INDEX_PATH);
            return value;
        }

        @Override
        public String read(String path) {
            try (InputStream input = SkillRegistry.class.getResourceAsStream(ROOT + path)) {
                if (input == null) return null;
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("读取 Skill 资源失败：" + path, e);
            }
        }
    }

    private final SkillSource source;
    private final int maxActiveSkills;
    private final Map<String, Skill> skills = new LinkedHashMap<>();
    private final Map<String, String> rawManifests = new LinkedHashMap<>();
    private final Map<String, String> resourceCache = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> regionCache = new ConcurrentHashMap<>();
    private final Map<String, String> fingerprintCache = new ConcurrentHashMap<>();

    @Autowired
    public SkillRegistry(List<AgentTool> tools, @Value("${policy.skills.max-active:3}") int maxActiveSkills) {
        this(new ClasspathSkillSource(), toolNames(tools), maxActiveSkills);
    }

    /** 非 Spring 场景（测试或本地编排）从 classpath 加载 Skill。 */
    public static SkillRegistry classpath(Set<String> registeredTools, int maxActiveSkills) {
        return new SkillRegistry(new ClasspathSkillSource(), registeredTools, maxActiveSkills);
    }

    /** 非 Spring 场景加载 classpath Skill；工具白名单注册校验只在 Spring 装配时执行。 */
    public static SkillRegistry local(int maxActiveSkills) {
        return new SkillRegistry(new ClasspathSkillSource(), null, maxActiveSkills);
    }

    SkillRegistry(SkillSource source, Set<String> registeredTools, int maxActiveSkills) {
        if (source == null) throw new IllegalArgumentException("Skill 资源来源不能为空");
        if (maxActiveSkills < 1) throw new IllegalArgumentException("policy.skills.max-active 必须大于零");
        this.source = source;
        this.maxActiveSkills = maxActiveSkills;
        Set<String> tools = registeredTools == null ? null : Set.copyOf(registeredTools);
        String index = source.index();
        if (index == null) throw new IllegalStateException("未找到 Skill 索引：skills/index.txt");
        Set<String> ids = parseIndex(index);
        for (String id : ids) {
            String path = id + "/SKILL.md";
            String raw = source.read(path);
            if (raw == null) throw new IllegalStateException("Skill 缺少 SKILL.md：" + path);
            String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
            skills.put(id, parse(id, normalized, tools));
            rawManifests.put(id, normalized);
        }
    }

    public List<Skill> all() {
        return List.copyOf(skills.values());
    }

    public Optional<Skill> find(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(skills.get(id));
    }

    public List<Skill> match(SkillMatchContext context) {
        if (context == null || context.mode() == null) return List.of();
        List<Skill> matched = new ArrayList<>();
        for (Skill skill : skills.values()) {
            if (!skill.modes().contains(context.mode())) continue;
            if (matchesTrigger(skill, context)) matched.add(skill);
        }
        matched.sort(Comparator.comparingInt(Skill::priority).reversed().thenComparing(Skill::id));
        if (matched.size() > maxActiveSkills) matched = new ArrayList<>(matched.subList(0, maxActiveSkills));
        return List.copyOf(matched);
    }

    /** 生成注入系统提示词的 Skill 指引；正文与参考资源只在首次需要时读取并缓存。 */
    public String guidance(List<Skill> matched) {
        return guidance(matched, null);
    }

    public String guidance(List<Skill> matched, String writingType) {
        if (matched == null || matched.isEmpty()) return "";
        String type = writingType == null || writingType.isBlank() ? null : writingType.strip().toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        for (Skill skill : matched) {
            Skill known = requireKnown(skill);
            if (out.length() > 0) out.append("\n\n");
            out.append("## 技能：").append(known.title()).append("\n\n").append(known.body());
            for (String path : known.instructions()) {
                out.append("\n\n### 参考：").append(path).append("\n\n")
                        .append(resourceByPath(known.id(), path).strip());
            }
            if (type != null) {
                String profile = known.byWritingType().get(type);
                if (profile != null) {
                    out.append("\n\n### 文种参考：").append(profile).append("\n\n")
                            .append(resourceByPath(known.id(), profile).strip());
                }
            }
        }
        return out.toString().strip();
    }

    /** 按命中的 Skill 工具白名单裁剪工具集；多个白名单取交集，未声明白名单的 Skill 不改变工具集。 */
    public ToolRegistry narrow(ToolRegistry base, List<Skill> matched) {
        if (base == null) throw new IllegalArgumentException("工具注册表不能为空");
        Set<String> allowed = null;
        if (matched != null) {
            for (Skill skill : matched) {
                Skill known = requireKnown(skill);
                if (known.tools().isEmpty()) continue;
                if (allowed == null) allowed = new LinkedHashSet<>(known.tools().get());
                else allowed.retainAll(known.tools().get());
            }
        }
        if (allowed == null) return base;
        Set<String> finalAllowed = allowed;
        return new ToolRegistry(base.all().stream()
                .filter(tool -> finalAllowed.contains(tool.name()))
                .toList());
    }

    /** 诊断用版本标识：id@version#内容指纹。 */
    public String versionTag(Skill skill) {
        Skill known = requireKnown(skill);
        String fingerprint = fingerprintCache.computeIfAbsent(known.id(), id -> fingerprint(known));
        return known.id() + "@" + known.version() + "#" + fingerprint;
    }

    Set<String> coveredRegions(Skill skill) {
        Skill known = requireKnown(skill);
        if (known.regionDictionary().isEmpty()) return Set.of();
        return regionCache.computeIfAbsent(known.id(), id -> {
            String text = resourceByPath(known.id(), known.regionDictionary().get());
            Set<String> regions = new LinkedHashSet<>();
            for (String token : text.strip().split("\\s+")) {
                if (!token.isBlank()) regions.add(token.strip());
            }
            return Set.copyOf(regions);
        });
    }

    /** 命中 Skill 声明的区域覆盖范围并集，供跨地区证据过滤使用。 */
    public Set<String> coveredRegions(List<Skill> matched) {
        if (matched == null || matched.isEmpty()) return Set.of();
        Set<String> regions = new LinkedHashSet<>();
        for (Skill skill : matched) regions.addAll(coveredRegions(skill));
        return Set.copyOf(regions);
    }

    private boolean matchesTrigger(Skill skill, SkillMatchContext context) {
        SkillTrigger trigger = skill.trigger();
        if (trigger.isModeOnly()) return true;
        if (trigger.region()) {
            var scope = context.scope();
            if (scope == null || scope.national() || scope.regions().isEmpty()) return false;
            Set<String> covered = coveredRegions(skill);
            if (!scope.regions().stream().allMatch(covered::contains)) return false;
        }
        if (trigger.hasIntentCondition() && !trigger.matchesIntent(context.intents(), context.question())) {
            return false;
        }
        return trigger.matchesWritingType(context.writingType());
    }

    private String resourceByPath(String skillId, String path) {
        String key = skillId + "/" + path;
        return resourceCache.computeIfAbsent(key, ignored -> {
            String content = source.read(key);
            if (content == null) throw new IllegalStateException("Skill 资源文件缺失：" + key);
            return content;
        });
    }

    private Set<String> declaredResources(Skill skill) {
        Set<String> paths = new TreeSet<>();
        paths.addAll(skill.instructions());
        paths.addAll(skill.byWritingType().values());
        skill.regionDictionary().ifPresent(paths::add);
        return paths;
    }

    private String fingerprint(Skill skill) {
        StringBuilder material = new StringBuilder();
        appendPart(material, "SKILL.md", rawManifests.getOrDefault(skill.id(), ""));
        for (String path : declaredResources(skill)) {
            appendPart(material, path, resourceByPath(skill.id(), path));
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static void appendPart(StringBuilder out, String name, String content) {
        out.append(name).append('\n').append(content == null ? "" : content).append("\n\0\n");
    }

    private Skill requireKnown(Skill skill) {
        if (skill == null) throw new IllegalArgumentException("Skill 不能为空");
        Skill known = skills.get(skill.id());
        if (known == null) throw new IllegalArgumentException("未注册的 Skill：" + skill.id());
        return known;
    }

    private static Set<String> toolNames(List<AgentTool> tools) {
        if (tools == null) return Set.of();
        return tools.stream().filter(tool -> tool != null && tool.name() != null && !tool.name().isBlank())
                .map(AgentTool::name).collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> parseIndex(String index) {
        Set<String> ids = new LinkedHashSet<>();
        for (String line : index.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            String value = line.strip();
            if (value.isEmpty() || value.startsWith("#")) continue;
            if (!SKILL_ID.matcher(value).matches()) throw new IllegalStateException("Skill 索引中的 ID 不合法：" + value);
            if (!ids.add(value)) throw new IllegalStateException("Skill 索引中的 ID 重复：" + value);
        }
        return ids;
    }

    private Skill parse(String expectedId, String raw, Set<String> registeredTools) {
        String[] lines = raw.split("\n", -1);
        if (lines.length == 0 || !lines[0].strip().equals("---")) {
            throw new IllegalStateException("Skill " + expectedId + " 缺少 YAML frontmatter");
        }
        int closing = -1;
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].strip().equals("---")) {
                closing = i;
                break;
            }
        }
        if (closing < 0) throw new IllegalStateException("Skill " + expectedId + " 的 frontmatter 未闭合");
        String yamlText = String.join("\n", java.util.Arrays.copyOfRange(lines, 1, closing));
        String body = String.join("\n", java.util.Arrays.copyOfRange(lines, closing + 1, lines.length)).strip();
        if (body.isEmpty()) throw new IllegalStateException("Skill " + expectedId + " 正文不能为空");
        if (body.length() > MAX_BODY_CHARS) {
            throw new IllegalStateException("Skill " + expectedId + " 正文过长（最多 " + MAX_BODY_CHARS + " 字符）");
        }
        Map<String, Object> root;
        try {
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(yamlText);
            root = stringKeyedMap(loaded, "frontmatter");
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException) throw e;
            throw new IllegalStateException("Skill " + expectedId + " frontmatter 解析失败：" + e.getMessage(), e);
        }
        for (String key : root.keySet()) {
            if (!TOP_LEVEL_KEYS.contains(key)) {
                throw new IllegalStateException("Skill " + expectedId + " 存在未知字段：" + key);
            }
        }
        String id = requiredString(root, "id", expectedId);
        if (!SKILL_ID.matcher(id).matches()) throw new IllegalStateException("Skill ID 格式无效：" + id);
        if (!id.equals(expectedId)) {
            throw new IllegalStateException("Skill ID 与目录不一致：" + id + " != " + expectedId);
        }
        String version = requiredString(root, "version", id);
        if (!VERSION.matcher(version).matches()) throw new IllegalStateException("Skill " + id + " 版本号格式无效：" + version);
        String name = requiredString(root, "name", id);
        if (!name.equals(id) || !SKILL_ID.matcher(name).matches()) {
            throw new IllegalStateException("Skill " + id + " 的 name 必须与目录一致且为小写字母/数字/连字符：" + name);
        }
        String title = optionalString(root, "title", id);
        if (title == null) title = name;
        if (title.length() > 80) throw new IllegalStateException("Skill " + id + " 的 title 过长（最多 80 字符）");
        String description = requiredString(root, "description", id);
        if (description.length() > MAX_DESCRIPTION_CHARS) {
            throw new IllegalStateException("Skill " + id + " description 过长（最多 " + MAX_DESCRIPTION_CHARS + " 字符）");
        }
        String whenToUse = requiredString(root, "when_to_use", id);
        if (whenToUse.length() > MAX_WHEN_TO_USE_CHARS) {
            throw new IllegalStateException("Skill " + id + " when_to_use 过长（最多 " + MAX_WHEN_TO_USE_CHARS + " 字符）");
        }
        Set<SkillMode> modes = parseModes(root, id);
        int priority = parsePriority(root, id);

        Map<String, Object> resources = optionalMap(root, "resources", id);
        for (String key : resources.keySet()) {
            if (!RESOURCE_KEYS.contains(key)) throw new IllegalStateException("Skill " + id + " 存在未知资源字段：" + key);
        }
        List<String> instructions = new ArrayList<>();
        for (String path : stringList(resources, "instructions", id)) {
            instructions.add(validPath(path, id, "instructions"));
        }
        Map<String, String> byWritingType = new LinkedHashMap<>();
        Map<String, Object> rawProfiles = optionalMap(resources, "by_writing_type", id);
        for (Map.Entry<String, Object> entry : rawProfiles.entrySet()) {
            String key = entry.getKey().strip().toLowerCase(Locale.ROOT);
            if (!PROFILE_KEY.matcher(key).matches()) {
                throw new IllegalStateException("Skill " + id + " 的 by_writing_type 键无效：" + entry.getKey());
            }
            if (!(entry.getValue() instanceof String path)) {
                throw new IllegalStateException("Skill " + id + " 的 by_writing_type 值必须为文件路径");
            }
            byWritingType.put(key, validPath(path, id, "by_writing_type." + key));
        }
        Optional<String> regions = Optional.empty();
        Object rawRegions = resources.get("regions");
        if (rawRegions != null) {
            if (!(rawRegions instanceof String path)) throw new IllegalStateException("Skill " + id + " 的 resources.regions 必须为文件路径");
            regions = Optional.of(validPath(path, id, "resources.regions"));
        }

        SkillTrigger trigger = parseTrigger(root, id);
        if (trigger.region() && regions.isEmpty()) {
            throw new IllegalStateException("Skill " + id + " 声明了 trigger.region 但缺少 resources.regions");
        }
        if (!trigger.region() && regions.isPresent()) {
            throw new IllegalStateException("Skill " + id + " 声明了 resources.regions 但未启用 trigger.region");
        }
        for (String path : new ArrayList<>(instructions)) requireDeclaredResource(id, path);
        for (Map.Entry<String, String> entry : byWritingType.entrySet()) requireDeclaredResource(id, entry.getValue());
        if (regions.isPresent()) requireDeclaredResource(id, regions.get());

        Optional<Set<String>> tools = Optional.empty();
        if (root.containsKey("tools")) {
            Set<String> whitelist = new LinkedHashSet<>();
            for (String tool : stringList(root, "tools", id)) {
                if (registeredTools != null && !registeredTools.contains(tool)) {
                    throw new IllegalStateException("Skill " + id + " 声明了未注册的工具：" + tool);
                }
                whitelist.add(tool);
            }
            tools = Optional.of(Set.copyOf(whitelist));
        }
        return new Skill(id, version, name, title, description, whenToUse, modes, priority, trigger, body,
                instructions, byWritingType, regions, tools);
    }

    private void requireDeclaredResource(String id, String path) {
        if (source.read(id + "/" + path) == null) {
            throw new IllegalStateException("Skill " + id + " 缺少资源文件：" + path);
        }
    }

    private static Set<SkillMode> parseModes(Map<String, Object> root, String id) {
        if (!root.containsKey("modes")) return Set.of(SkillMode.QA, SkillMode.RESEARCH);
        List<String> values = stringList(root, "modes", id);
        if (values.isEmpty()) throw new IllegalStateException("Skill " + id + " 的 modes 不能为空");
        Set<SkillMode> modes = new LinkedHashSet<>();
        for (String value : values) {
            try {
                modes.add(SkillMode.parse(value));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Skill " + id + "：" + e.getMessage());
            }
        }
        return Set.copyOf(modes);
    }

    private static int parsePriority(Map<String, Object> root, String id) {
        Object raw = root.get("priority");
        if (raw == null) return 0;
        if (!(raw instanceof Number number)) throw new IllegalStateException("Skill " + id + " 的 priority 必须为整数");
        return number.intValue();
    }

    private SkillTrigger parseTrigger(Map<String, Object> root, String id) {
        if (!root.containsKey("trigger")) return SkillTrigger.NONE;
        Map<String, Object> map = requiredMap(root, "trigger", id);
        for (String key : map.keySet()) {
            if (!TRIGGER_KEYS.contains(key)) throw new IllegalStateException("Skill " + id + " 存在未知触发字段：" + key);
        }
        boolean region = false;
        if (map.containsKey("region")) {
            if (!Boolean.TRUE.equals(map.get("region"))) {
                throw new IllegalStateException("Skill " + id + " 的 trigger.region 只能为 true");
            }
            region = true;
        }
        Set<String> labels = new LinkedHashSet<>();
        List<Pattern> patterns = new ArrayList<>();
        if (map.containsKey("intent")) {
            Map<String, Object> intent = requiredMap(map, "intent", id);
            for (String key : intent.keySet()) {
                if (!Set.of("labels", "patterns").contains(key)) {
                    throw new IllegalStateException("Skill " + id + " 存在未知 intent 字段：" + key);
                }
            }
            for (String label : stringList(intent, "labels", id)) {
                String normalized = label.strip().toLowerCase(Locale.ROOT);
                if (!INTENT_LABEL.matcher(normalized).matches()) {
                    throw new IllegalStateException("Skill " + id + " 的 intent label 无效：" + label);
                }
                labels.add(normalized);
            }
            for (String pattern : stringList(intent, "patterns", id)) {
                if (pattern.isBlank()) throw new IllegalStateException("Skill " + id + " 的 intent pattern 不能为空");
                try {
                    patterns.add(Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
                } catch (RuntimeException e) {
                    throw new IllegalStateException("Skill " + id + " 的 intent pattern 无法编译：" + pattern);
                }
            }
            if (labels.isEmpty() && patterns.isEmpty()) {
                throw new IllegalStateException("Skill " + id + " 的 trigger.intent 至少需要 labels 或 patterns");
            }
        }
        Set<String> writingTypes = new LinkedHashSet<>();
        if (map.containsKey("writing_type")) {
            Object raw = map.get("writing_type");
            if (raw instanceof String value) {
                writingTypes.add(validWritingType(value, id));
            } else if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof String value)) {
                        throw new IllegalStateException("Skill " + id + " 的 trigger.writing_type 必须为字符串列表");
                    }
                    writingTypes.add(validWritingType(value, id));
                }
            } else {
                throw new IllegalStateException("Skill " + id + " 的 trigger.writing_type 必须为字符串或字符串列表");
            }
            if (writingTypes.isEmpty()) throw new IllegalStateException("Skill " + id + " 的 trigger.writing_type 不能为空");
        }
        return new SkillTrigger(region, labels, patterns, writingTypes);
    }

    private static String validWritingType(String value, String id) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (!normalized.equals("*") && !PROFILE_KEY.matcher(normalized).matches()) {
            throw new IllegalStateException("Skill " + id + " 的文种标识无效：" + value);
        }
        return normalized;
    }

    private static String validPath(String value, String id, String field) {
        String path = value == null ? "" : value.strip();
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains("..") || path.contains("\0")) {
            throw new IllegalStateException("Skill " + id + " 的资源路径不安全：" + value);
        }
        return path;
    }

    private static String requiredString(Map<String, Object> map, String key, String id) {
        Object value = map.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalStateException("Skill " + id + " 缺少必填字段：" + key);
        }
        return text.strip();
    }

    private static String optionalString(Map<String, Object> map, String key, String id) {
        Object value = map.get(key);
        if (value == null) return null;
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalStateException("Skill " + id + " 的字段 " + key + " 必须为非空字符串");
        }
        return text.strip();
    }

    private static List<String> stringList(Map<String, Object> map, String key, String id) {
        if (!map.containsKey(key) || map.get(key) == null) return List.of();
        Object raw = map.get(key);
        if (!(raw instanceof List<?> list)) throw new IllegalStateException("Skill " + id + " 的字段 " + key + " 必须为列表");
        List<String> values = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text) || text.isBlank()) {
                throw new IllegalStateException("Skill " + id + " 的字段 " + key + " 只能包含非空字符串");
            }
            values.add(text.strip());
        }
        return values;
    }

    private static Map<String, Object> requiredMap(Map<String, Object> map, String key, String id) {
        Object raw = map.get(key);
        if (raw == null) throw new IllegalStateException("Skill " + id + " 缺少字段：" + key);
        return stringKeyedMap(raw, "Skill " + id + " 的 " + key);
    }

    private static Map<String, Object> optionalMap(Map<String, Object> map, String key, String id) {
        Object raw = map.get(key);
        if (raw == null) return Map.of();
        return stringKeyedMap(raw, "Skill " + id + " 的 " + key);
    }

    private static Map<String, Object> stringKeyedMap(Object raw, String label) {
        if (!(raw instanceof Map<?, ?> map)) throw new IllegalStateException(label + " 必须为映射");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalStateException(label + " 的键必须为字符串");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }
}
