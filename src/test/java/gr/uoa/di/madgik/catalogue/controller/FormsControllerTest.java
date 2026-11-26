/*
 * Copyright 2021-2026 OpenAIRE AMKE
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package gr.uoa.di.madgik.catalogue.controller;

import gr.uoa.di.madgik.catalogue.domain.Model;
import gr.uoa.di.madgik.catalogue.service.ModelService;
import gr.uoa.di.madgik.registry.domain.ResourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FormsControllerTest {

    private final ModelService modelService = mock(ModelService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new FormsController(modelService)).build();
    }

    @Test
    void modelsAreServedUnderBothPrefixes() throws Exception {
        when(modelService.get("m1")).thenReturn(new Model());

        mvc.perform(get("/forms/models/m1")).andExpect(status().isOk());
        mvc.perform(get("/models/m1")).andExpect(status().isOk());
    }

    @Test
    void deleteReturnsNoContent() throws Exception {
        mvc.perform(delete("/forms/models/m1")).andExpect(status().isNoContent());
        mvc.perform(delete("/models/m1")).andExpect(status().isNoContent());
    }

    @Test
    void bulkDeleteIsNotExposed() throws Exception {
        mvc.perform(delete("/forms/models")).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void resourceTypePreviewIsOnlyUnderFormsAndReturnsOk() throws Exception {
        when(modelService.generateResourceType(any(Model.class))).thenReturn(new ResourceType());

        mvc.perform(post("/forms/resourceTypes").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());
        mvc.perform(post("/resourceTypes").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
    }
}
