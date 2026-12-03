/*
 * Copyright 2026 Hyland Software, Inc. and its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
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
    assertThatThrownBy(() -> new PathTemplate("relative/{x}"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void fileNamesWithCharactersAlfrescoRejectsAreSanitized() {
    var withColon =
        new DiscoveryResult.Item(
            "s",
            "001A",
            DiscoveryResult.Kind.FILE,
            "068X",
            null,
            1,
            "ti:me",
            "diff",
            1,
            null,
            null);
    var noExtension =
        new DiscoveryResult.Item(
            "s", "001A", DiscoveryResult.Kind.FILE, "068Y", null, 1, "notes", null, 1, null, null);
    var unusable =
        new DiscoveryResult.Item(
            "s", "001A", DiscoveryResult.Kind.FILE, "068Z", null, 1, "..", null, 1, null, null);

    assertThat(withColon.fileName()).isEqualTo("ti_me.diff");
    assertThat(noExtension.fileName()).isEqualTo("notes");
    assertThat(unusable.fileName())
        .isEqualTo("068Z"); // nothing usable left: fall back to the Salesforce ID
  }

  @Test
  void sanitizeReplacesIllegalCharactersAndTrims() {
    assertThat(NameSanitizer.sanitize("Acme/East: \"HQ\"? ")).isEqualTo("Acme_East_ _HQ__");
    assertThat(NameSanitizer.sanitize("name. ")).isEqualTo("name");
    assertThat(NameSanitizer.sanitize("..")).isNull();
    assertThat(NameSanitizer.sanitize(null)).isNull();
  }
}
