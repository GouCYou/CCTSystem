package cn.cctstudio.cctsystem.core.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ConfigLoader {
    private static final Pattern ENVIRONMENT_VARIABLE = Pattern.compile(
        "\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}"
    );

    private final ObjectMapper mapper;
    private final Function<String, String> environment;

    public ConfigLoader() {
        this(System::getenv);
    }

    ConfigLoader(Function<String, String> environment) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.mapper = new ObjectMapper(new YAMLFactory())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setPropertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE);
    }

    /** Copy only proxy settings from the shared template, without expanding environment secrets. */
    public void writeProxyDefaults(java.io.InputStream template, Path target) throws IOException {
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(template);
        root.retain("network-id", "server-id", "node-id", "database", "bridge", "server-list", "vanish");
        root.putArray("roles").add("proxy").add("network-authority").add("skin-authority");
        Files.writeString(target, mapper.writeValueAsString(root), java.nio.file.StandardOpenOption.CREATE_NEW);
    }

    public CctConfig load(Path path) {
        try {
            String source = Files.readString(path);
            CctConfig config = mapper.readValue(resolveEnvironment(source), CctConfig.class);
            ConfigValidator.validate(config);
            return config;
        } catch (IOException exception) {
            throw new ConfigException("Unable to read CCTSystem config: " + path, exception);
        }
    }

    String resolveEnvironment(String source) {
        Matcher matcher = ENVIRONMENT_VARIABLE.matcher(source);
        StringBuilder resolved = new StringBuilder(source.length());
        while (matcher.find()) {
            String value = environment.apply(matcher.group(1));
            if (value == null) {
                value = matcher.group(2);
            }
            if (value == null) {
                throw new ConfigException("Missing required environment variable: " + matcher.group(1));
            }
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }
}
