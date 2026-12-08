package dev.cogito;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import dev.cogito.ui.LlmSettingsScreen;

/** Optional ModMenu integration: opens the model provider settings from the mod list Config button. */
public final class CogitoModMenu implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return LlmSettingsScreen::new;
    }
}
