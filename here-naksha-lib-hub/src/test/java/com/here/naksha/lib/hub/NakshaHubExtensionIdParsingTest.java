/*
 * Copyright (C) 2017-2026 HERE Europe B.V.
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
 *
 * SPDX-License-Identifier: Apache-2.0
 * License-Filename: LICENSE
 */
package com.here.naksha.lib.hub;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.here.naksha.lib.hub.NakshaHub.ParsedExtensionId;
import org.junit.jupiter.api.Test;

class NakshaHubExtensionIdParsingTest {

  @Test
  void parseExtensionId_valid() {
    ParsedExtensionId parsed = NakshaHub.parseExtensionId("dev:dcu-handler-validation");
    assertEquals("dev", parsed.env());
    assertEquals("-", parsed.versionSegment());
    assertFalse(parsed.isGlobal());

    parsed = NakshaHub.parseExtensionId("dev:dcu-handler-validation:-");
    assertEquals("dev", parsed.env());
    assertEquals("-", parsed.versionSegment());
    assertFalse(parsed.isGlobal());

    parsed = NakshaHub.parseExtensionId("-:dcu-handler-validation:1.3.0");
    assertEquals("dcu-handler-validation", parsed.name());
    assertEquals("1.3.0", parsed.versionSegment());
    assertTrue(parsed.isGlobal());

    parsed = NakshaHub.parseExtensionId("-:dcu-handler-validation:latest");
    assertEquals("latest", parsed.versionSegment());
    assertTrue(parsed.isGlobal());

    parsed = NakshaHub.parseExtensionId("-:dcu-handler-validation:1.3.0-rc1");
    assertEquals("1.3.0-rc1", parsed.versionSegment());
    assertTrue(parsed.isGlobal());
  }

  @Test
  void parseExtensionId_invalid() {
    assertNull(NakshaHub.parseExtensionId("dcu-handler-validation"));
    assertNull(NakshaHub.parseExtensionId("dev:dcu-handler-validation:1.3.0:extra"));
    assertNull(NakshaHub.parseExtensionId("-:dcu-handler-validation"));
    assertNull(NakshaHub.parseExtensionId("-:dcu-handler-validation:-"));
    assertNull(NakshaHub.parseExtensionId("dev:dcu-handler-validation:1.3.0"));
    assertNull(NakshaHub.parseExtensionId(":dcu-handler-validation"));
    assertNull(NakshaHub.parseExtensionId("-::latest"));
    assertNull(NakshaHub.parseExtensionId("dev:dcu-handler-validation:"));
    assertNull(NakshaHub.parseExtensionId("-:dcu-handler-validation:garbage"));
  }
}
