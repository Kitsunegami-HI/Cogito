package dev.cogito.compat;

import dev.cogito.Config;
import dev.cogito.llm.Chat;
import dev.cogito.llm.Conversation;
import dev.cogito.llm.LlmException;
import dev.cogito.llm.LlmSettings;
import dev.cogito.llm.Provider;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

/**
 * Minecraft 1.21.1 (Fabric): loads the three LLM SDKs and their dependencies in an isolated child-first
 * {@link URLClassLoader} unpacked from {@code META-INF/cogito-sdk/}, rather than exposing 40+ transitive jars
 * through Fabric Jar-in-Jar into the flat {@code KnotClassLoader} (where {@code kotlin-stdlib}, OkHttp, Jackson,
 * etc. collide with Fabric Language Kotlin and other mods).
 * When running from loose IDE/Gradle dev classes (no bundle index), falls back to the caller classloader.
 */
public final class SdkProviders {
    private static final String SDK_PREFIX = "META-INF/cogito-sdk/";
    private static final String INDEX_RESOURCE = SDK_PREFIX + "index.txt";
    private static final String ANTHROPIC_CLASS = "dev.cogito.llm.AnthropicProvider";
    private static final String OPENAI_CLASS = "dev.cogito.llm.OpenAiProvider";
    private static final String GEMINI_CLASS = "dev.cogito.llm.GeminiProvider";

    private static volatile ClassLoader isolatedLoader;
    private static boolean initialized;

    private SdkProviders() {}

    public static Provider create(LlmSettings.Profile profile, String key) {
        String className = switch (profile.kind()) {
            case ANTHROPIC -> ANTHROPIC_CLASS;
            case OPENAI -> OPENAI_CLASS;
            case GEMINI -> GEMINI_CLASS;
        };
        ClassLoader loader = sdkLoader();
        return callWithContextLoader(loader, () -> {
            try {
                Class<?> cls = Class.forName(className, true, loader);
                Constructor<?> ctor = cls.getConstructor(LlmSettings.Profile.class, String.class);
                Provider inner = (Provider) ctor.newInstance(profile, key);
                return loader == SdkProviders.class.getClassLoader() ? inner : new ContextProvider(inner, loader);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new LlmException("Could not initialize " + profile.kind() + " SDK: " + cause, cause);
            } catch (ReflectiveOperationException e) {
                throw new LlmException("Could not load " + profile.kind() + " SDK: " + e, e);
            }
        });
    }

    private static ClassLoader sdkLoader() {
        ClassLoader existing = isolatedLoader;
        if (initialized) {
            return existing != null ? existing : SdkProviders.class.getClassLoader();
        }
        synchronized (SdkProviders.class) {
            if (initialized) {
                return isolatedLoader != null ? isolatedLoader : SdkProviders.class.getClassLoader();
            }
            ClassLoader self = SdkProviders.class.getClassLoader();
            URL indexUrl = self.getResource(INDEX_RESOURCE);
            if (indexUrl == null) {
                initialized = true;
                return self;
            }
            try {
                BundleSpec spec = readIndex(indexUrl);
                Path cacheBase = cacheRoot();
                Path bundleDir = cacheBase.resolve(spec.hash);
                ensureExtracted(self, bundleDir, spec.jars);
                pruneOldCaches(cacheBase, spec.hash);
                URL[] urls = new URL[spec.jars.size()];
                for (int i = 0; i < spec.jars.size(); i++) {
                    urls[i] = bundleDir.resolve(spec.jars.get(i)).toUri().toURL();
                }
                isolatedLoader = new SdkClassLoader(urls, self);
                initialized = true;
                return isolatedLoader;
            } catch (IOException e) {
                throw new LlmException("Failed to unpack isolated LLM SDK bundle: " + e.getMessage(), e);
            }
        }
    }

    private static BundleSpec readIndex(URL indexUrl) throws IOException {
        String text;
        try (InputStream in = indexUrl.openStream()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String hash = "default";
        List<String> jars = new ArrayList<>();
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#hash=")) {
                String value = line.substring("#hash=".length()).trim();
                if (!value.isEmpty()) {
                    hash = value;
                }
                continue;
            }
            if (!line.startsWith("#")) {
                jars.add(line);
            }
        }
        if (jars.isEmpty()) {
            throw new IOException("Empty SDK bundle index at " + INDEX_RESOURCE);
        }
        return new BundleSpec(hash, jars);
    }

    private static Path cacheRoot() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameDirectory != null) {
                return Config.home().resolve("sdk-cache");
            }
        } catch (Throwable ignored) {
            // Standalone verification runs without initializing the full Minecraft client.
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "cogito-sdk-cache");
    }

    private static void ensureExtracted(ClassLoader resources, Path dir, List<String> jars) throws IOException {
        Path ready = dir.resolve(".ready");
        if (Files.exists(ready) && allExist(dir, jars)) {
            return;
        }
        Files.createDirectories(dir);
        for (String name : jars) {
            Path target = dir.resolve(name);
            if (Files.exists(target)) {
                continue;
            }
            String resourcePath = SDK_PREFIX + name;
            try (InputStream in = resources.getResourceAsStream(resourcePath)) {
                if (in == null) {
                    throw new IOException("Missing bundled SDK archive: " + resourcePath);
                }
                Path tmp = Files.createTempFile(dir, name, ".tmp");
                try {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    } catch (FileAlreadyExistsException ignored) {
                        // Another worker finished extracting the same jar first.
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        }
        Files.writeString(ready, "ok\n", StandardCharsets.UTF_8);
    }

    private static boolean allExist(Path dir, List<String> jars) {
        for (String name : jars) {
            if (!Files.exists(dir.resolve(name))) {
                return false;
            }
        }
        return true;
    }

    private static void pruneOldCaches(Path cacheRoot, String keepHash) {
        try (Stream<Path> children = Files.list(cacheRoot)) {
            children.filter(Files::isDirectory)
                    .filter(p -> !p.getFileName().toString().equals(keepHash))
                    .forEach(SdkProviders::deleteTreeQuietly);
        } catch (IOException ignored) {
            // Best-effort cleanup of stale unpacked SDK directories.
        }
    }

    private static void deleteTreeQuietly(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // On Windows, jars opened by an earlier process stay locked; leave them alone.
                }
            });
        } catch (IOException ignored) {
            // Ignore cleanup errors.
        }
    }

    private static <T> T callWithContextLoader(ClassLoader loader, Callable<T> action) {
        Thread current = Thread.currentThread();
        ClassLoader prev = current.getContextClassLoader();
        current.setContextClassLoader(loader);
        try {
            return action.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            current.setContextClassLoader(prev);
        }
    }

    private static void runWithContextLoader(ClassLoader loader, Runnable action) {
        Thread current = Thread.currentThread();
        ClassLoader prev = current.getContextClassLoader();
        current.setContextClassLoader(loader);
        try {
            action.run();
        } finally {
            current.setContextClassLoader(prev);
        }
    }

    private static final class BundleSpec {
        final String hash;
        final List<String> jars;

        BundleSpec(String hash, List<String> jars) {
            this.hash = hash;
            this.jars = jars;
        }
    }

    /** Child-first loader so Kotlin, OkHttp, Jackson, Protobuf, etc. stay invisible to Forge's module layer and other mods. */
    private static final class SdkClassLoader extends URLClassLoader {
        private static final String[] PARENT_FIRST_PREFIXES = {
                "java.",
                "javax.",
                "jdk.",
                "sun.",
                "com.sun.",
                "org.w3c.",
                "org.xml.",
                "org.ietf.",
                "org.slf4j.",
                "com.google.gson.",
                "com.google.common.",
                "org.apache.http.",
                "org.apache.commons.",
                "dev.cogito.",
        };

        private static final String[] BLOCKED_PARENT_RESOURCE_PREFIXES = {
                "kotlin/",
                "META-INF/services/kotlin.",
                "META-INF/services/com.fasterxml.",
                "META-INF/services/io.grpc.",
                "META-INF/services/io.opentelemetry.",
                "META-INF/services/com.google.",
        };

        SdkClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    if (isParentFirst(name)) {
                        loaded = super.loadClass(name, false);
                    } else {
                        try {
                            loaded = findClass(name);
                        } catch (ClassNotFoundException ignored) {
                            loaded = super.loadClass(name, false);
                        }
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        @Override
        public URL getResource(String name) {
            URL child = findResource(name);
            if (child != null) {
                return child;
            }
            if (isBlockedParentResource(name)) {
                return null;
            }
            ClassLoader parent = getParent();
            return parent == null ? null : parent.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            List<URL> all = new ArrayList<>();
            Enumeration<URL> own = findResources(name);
            while (own.hasMoreElements()) {
                all.add(own.nextElement());
            }
            if (!isBlockedParentResource(name)) {
                ClassLoader parent = getParent();
                if (parent != null) {
                    Enumeration<URL> parentRes = parent.getResources(name);
                    while (parentRes.hasMoreElements()) {
                        all.add(parentRes.nextElement());
                    }
                }
            }
            return Collections.enumeration(all);
        }

        private static boolean isParentFirst(String name) {
            if (isIsolatedProviderClass(name)) {
                return false;
            }
            for (String prefix : PARENT_FIRST_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isIsolatedProviderClass(String name) {
            return matchesClassOrNested(name, ANTHROPIC_CLASS)
                    || matchesClassOrNested(name, OPENAI_CLASS)
                    || matchesClassOrNested(name, GEMINI_CLASS);
        }

        private static boolean matchesClassOrNested(String name, String base) {
            return name.equals(base) || name.startsWith(base + "$");
        }

        private static boolean isBlockedParentResource(String name) {
            if (name.endsWith(".kotlin_module")) {
                return true;
            }
            for (String prefix : BLOCKED_PARENT_RESOURCE_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final class ContextProvider implements Provider {
        private final Provider delegate;
        private final ClassLoader loader;

        ContextProvider(Provider delegate, ClassLoader loader) {
            this.delegate = delegate;
            this.loader = loader;
        }

        @Override
        public Conversation start(Chat.Request request) {
            Conversation inner = callWithContextLoader(loader, () -> delegate.start(request));
            return new ContextConversation(inner, loader);
        }

        @Override
        public List<String> models() {
            return callWithContextLoader(loader, delegate::models);
        }

        @Override
        public void close() {
            runWithContextLoader(loader, delegate::close);
        }
    }

    private static final class ContextConversation implements Conversation {
        private final Conversation delegate;
        private final ClassLoader loader;

        ContextConversation(Conversation delegate, ClassLoader loader) {
            this.delegate = delegate;
            this.loader = loader;
        }

        @Override
        public void user(List<Chat.Part> parts) {
            runWithContextLoader(loader, () -> delegate.user(parts));
        }

        @Override
        public Chat.Reply send() {
            return callWithContextLoader(loader, delegate::send);
        }

        @Override
        public void results(List<Chat.Result> results, List<Chat.Part> after) {
            runWithContextLoader(loader, () -> delegate.results(results, after));
        }
    }
}
