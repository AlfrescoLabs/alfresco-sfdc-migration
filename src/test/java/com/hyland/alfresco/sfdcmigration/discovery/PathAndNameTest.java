package com.hyland.alfresco.sfdcmigration.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

class PathAndNameTest {

    @Test
    void resolvesPlaceholders() {
        var t = new PathTemplate("/Company Home/Sites/{site}/{objectFolder}");

        String path = t.resolve(Map.of("site", "sfdc", "objectFolder", "Account")::get);

        assertThat(path).isEqualTo("/Company Home/Sites/sfdc/Account");
        assertThat(t.placeholders()).containsExactly("site", "objectFolder");
    }

    @Test
    void nullBlankOrIllegalPlaceholderValuesFail() {
        var t = new PathTemplate("/a/{x}");

        assertThatThrownBy(() -> t.resolve(k -> null)).isInstanceOf(PathResolutionException.class);
        assertThatThrownBy(() -> t.resolve(k -> "  ")).isInstanceOf(PathResolutionException.class);
        assertThatThrownBy(() -> t.resolve(k -> "a/b")).isInstanceOf(PathResolutionException.class);
        assertThatThrownBy(() -> t.resolve(k -> "ends.")).isInstanceOf(PathResolutionException.class);
    }

    @Test
    void templateMustStartAtRoot() {
        assertThatThrownBy(() -> new PathTemplate("relative/{x}")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sanitizeReplacesIllegalCharactersAndTrims() {
        assertThat(NameSanitizer.sanitize("Acme/East: \"HQ\"? ")).isEqualTo("Acme_East_ _HQ__");
        assertThat(NameSanitizer.sanitize("name. ")).isEqualTo("name");
        assertThat(NameSanitizer.sanitize("..")).isNull();
        assertThat(NameSanitizer.sanitize(null)).isNull();
    }
}
