package dev.cogito.compat;

import dev.cogito.llm.AnthropicProvider;
import dev.cogito.llm.GeminiProvider;
import dev.cogito.llm.LlmSettings;
import dev.cogito.llm.OpenAiProvider;
import dev.cogito.llm.Provider;

/** Creates the model SDK provider directly inside the mod's own module layer on Minecraft 1.21.1. */
public final class SdkProviders {
    private SdkProviders() {}

    public static Provider create(LlmSettings.Profile profile, String key) {
        return switch (profile.kind()) {
            case ANTHROPIC -> new AnthropicProvider(profile, key);
            case OPENAI -> new OpenAiProvider(profile, key);
            case GEMINI -> new GeminiProvider(profile, key);
        };
    }
}
