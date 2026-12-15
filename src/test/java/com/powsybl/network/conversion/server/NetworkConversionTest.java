/**
 * Copyright (c) 2019-2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.network.conversion.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Feature;
import com.google.common.jimfs.Jimfs;
import com.google.common.jimfs.PathType;
import com.powsybl.cgmes.conformity.CgmesConformity1Catalog;
import com.powsybl.cgmes.conversion.CgmesImport;
import com.powsybl.commons.PowsyblException;
import com.powsybl.commons.datasource.DirectoryDataSource;
import com.powsybl.commons.datasource.ReadOnlyDataSource;
import com.powsybl.commons.datasource.ResourceDataSource;
import com.powsybl.commons.datasource.ResourceSet;
import com.powsybl.commons.report.ReportNode;
import com.powsybl.iidm.network.*;
import com.powsybl.iidm.serde.XMLImporter;
import com.powsybl.network.conversion.server.dto.BoundaryInfos;
import com.powsybl.network.conversion.server.dto.CaseInfos;
import com.powsybl.network.conversion.server.dto.CompressionType;
import com.powsybl.network.conversion.server.dto.EquipmentInfos;
import com.powsybl.network.conversion.server.dto.ExportNetworkInfos;
import com.powsybl.network.conversion.server.dto.TombstonedEquipmentInfos;
import com.powsybl.network.store.client.NetworkStoreService;
import com.powsybl.network.store.client.PreloadingStrategy;
import com.powsybl.network.store.iidm.impl.NetworkFactoryImpl;
import com.powsybl.network.store.iidm.impl.NetworkImpl;
import com.powsybl.ws.commons.error.PowsyblWsProblemDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.stream.binder.test.OutputDestination;
import org.springframework.cloud.stream.binder.test.TestChannelBinder;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.powsybl.network.conversion.server.NetworkConversionConstants.TMP_DIR;
import static com.powsybl.network.conversion.server.NetworkConversionService.TYPES_FOR_INDEXING;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author Abdelsalem Hedhili <abdelsalem.hedhili at rte-france.com>
 * @author Franck Lecuyer <franck.lecuyer at rte-france.com>
 */
@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ContextConfigurationWithTestChannel
class NetworkConversionTest {

    private static final String IMPORT_CASE_ERROR_MESSAGE = "An error occured while importing case";

    private static final String NETWORK_EXPORT_START = "network.export.start";

    private static final String NETWORK_EXPORT_FINISHED = "network.export.finished";

    private static final String CASE_EXPORT_START = "case.export.start";

    private static final String CASE_EXPORT_FINISHED = "case.export.finished";

    private static final Map<String, Object> EMPTY_PARAMETERS = new HashMap<>();

    FileSystem fileSystem;

    @Autowired
    private MockMvc mvc;

    @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS)
    @Qualifier("caseServerRest")
    private RestClient caseServerRest;

    @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS)
    @Qualifier("geoDataRest")
    private RestClient geoDataRest;

    @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS)
    @Qualifier("reportServer")
    private RestClient reportServerRest;

    @MockitoSpyBean
    private NetworkConversionService networkConversionService;

    @MockitoBean
    private NetworkStoreService networkStoreClient;

    @Autowired
    private OutputDestination output;

    @Autowired
    private TestChannelBinder testChannelBinder;

    @Autowired
    private ObjectMapper mapper;

    @MockitoBean
    private S3Client s3Client;

    @MockitoBean
    private ImportersLoader importersLoader;

    private Importer xiidmImporter;

    private Importer cgmesImporter;

    private NetworkFactory networkFactory;

    @BeforeEach
    void setup() throws IOException {
        fileSystem = Jimfs.newFileSystem(provideJimfsUnixConfigurationWithPosixFileAttributes());

        xiidmImporter = spy(new XMLImporter());
        cgmesImporter = spy(new CgmesImport());
        given(importersLoader.loadImporters()).willReturn(List.of(xiidmImporter, cgmesImporter));

        networkFactory = new NetworkFactoryImpl();
        given(networkStoreClient.getNetworkFactory()).willReturn(networkFactory);

        networkConversionService.setFileSystem(fileSystem);
        networkConversionService.setCaseServerRest(caseServerRest);
        networkConversionService.setReportServerRest(reportServerRest);
        testChannelBinder.resetLastError();

        createStorageDir();
    }

    @AfterEach
    void tearDown() throws IOException {
        fileSystem.close();
    }

    @Test
    void test() throws Exception {
        try (InputStream inputStream = getClass().getResourceAsStream("/testCase.xiidm")) {
            assertNotNull(inputStream);
            byte[] networkByte = inputStream.readAllBytes();

            given(caseServerRest.get().uri(any(String.class)).retrieve().body(byte[].class)).willReturn(networkByte);

            ReadOnlyDataSource dataSource = new ResourceDataSource("testCase", new ResourceSet("", "testCase.xiidm"));
            Network network = new XMLImporter().importData(dataSource, new NetworkFactoryImpl(), null);

            doReturn(network).when(xiidmImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));
            UUID randomUuid = UUID.fromString("78e13f90-f351-4c2e-a383-2ad08dd5f8fb");
            given(networkStoreClient.getNetworkUuid(network)).willReturn(randomUuid);

            UUID reportUuid = UUID.fromString("11111111-f351-4c2e-a383-2ad08dd5f8fb");
            given(reportServerRest.put()
                    .uri(eq("/v1/reports/" + reportUuid))
                    .contentType(eq(MediaType.APPLICATION_JSON))
                    .body(any(String.class))
                    .retrieve()
                    .toEntity(ReportNode.class))
                .willReturn(new ResponseEntity<>(HttpStatus.OK));

            String caseUuid = UUID.randomUUID().toString();
            given(caseServerRest.get()
                    .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(UUID.fromString(caseUuid)))
                    .retrieve()
                    .body(String.class))
                .willReturn("testCase");

            given(caseServerRest.get()
                    .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                    .retrieve()
                    .body(CaseInfos.class))
                .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase.xiidm", "XIIDM"));

            MvcResult mvcResult = mvc.perform(post("/v1/networks")
                .param("caseUuid", caseUuid)
                .param("reportUuid", UUID.randomUUID().toString())
                .param("isAsyncRun", "false")
                .param("caseFormat", "XIIDM"))
                .andExpect(status().isOk())
                .andReturn();

            assertEquals("{\"networkUuid\":\"" + randomUuid + "\",\"networkId\":\"20140116_0830_2D4_UX1_pst\"}", mvcResult.getResponse().getContentAsString());
            assertFalse(network.getVariantManager().getVariantIds().contains("first_variant_id"));

            mvc.perform(post("/v1/networks")
                .param("caseUuid", caseUuid)
                .param("variantId", "first_variant_id")
                .param("isAsyncRun", "false")
                .param("reportUuid", UUID.randomUUID().toString())
                .param("caseFormat", "XIIDM"))
                .andExpect(status().isOk());
            mvc.perform(post("/v1/networks")
                .param("caseUuid", caseUuid)
                .param("variantId", "second_variant_id")
                .param("isAsyncRun", "false")
                .param("reportUuid", UUID.randomUUID().toString())
                .param("caseFormat", "XIIDM"))
                .andExpect(status().isOk());

            assertImporterSelectedByFormatOnly();
            verify(cgmesImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
            verify(networkStoreClient).cloneVariant(randomUuid, VariantManagerConstants.INITIAL_VARIANT_ID, "first_variant_id");
            verify(networkStoreClient).cloneVariant(randomUuid, VariantManagerConstants.INITIAL_VARIANT_ID, "second_variant_id");
            //Since the test reuses the same network object, we manually clone the variants so that the rest of the test works
            network.getVariantManager().cloneVariant(VariantManagerConstants.INITIAL_VARIANT_ID, "first_variant_id");
            network.getVariantManager().cloneVariant(VariantManagerConstants.INITIAL_VARIANT_ID, "second_variant_id");

            mvc.perform(get("/v1/export/formats"))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andReturn();

            UUID notFoundNetworkUuid = UUID.randomUUID();
            given(networkStoreClient.getNetwork(notFoundNetworkUuid)).willThrow(new PowsyblException("Network " + notFoundNetworkUuid + " not found"));
            given(networkStoreClient.getNetwork(any(UUID.class), eq(PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW))).willReturn(network);

            UUID exportNetworkUuid1 = UUID.randomUUID();
            String receiver = "test receiver";
            mvc.perform(post("/v1/networks/{networkUuid}/export/{format}", exportNetworkUuid1, "XIIDM").param("receiver", receiver))
                    .andExpect(status().isOk())
                    .andReturn();
            Message<byte[]> startMessage1 = output.receive(1000, NETWORK_EXPORT_START);
            assertNotNull(startMessage1);
            assertEquals(String.valueOf(exportNetworkUuid1), mapper.readValue(startMessage1.getPayload(), String.class));
            assertEquals("XIIDM", startMessage1.getHeaders().get(NotificationService.HEADER_FORMAT));
            assertEquals(CompressionType.ZIP.name(), startMessage1.getHeaders().get(NotificationService.HEADER_COMPRESSION));

            Message<byte[]> successMessage1 = output.receive(1000, NETWORK_EXPORT_FINISHED);
            assertNotNull(successMessage1);
            assertNotNull(successMessage1.getHeaders().get(NotificationService.HEADER_EXPORT_UUID));

            UUID exportNetworkUuid2 = UUID.randomUUID();
            mvc.perform(post("/v1/networks/{networkUuid}/export/{format}", exportNetworkUuid2, "XIIDM").param("variantId", "second_variant_id").param("receiver", receiver))
                    .andExpect(status().isOk())
                    .andReturn();

            Message<byte[]> startMessage2 = output.receive(1000, NETWORK_EXPORT_START);
            assertNotNull(startMessage2);
            assertEquals(String.valueOf(exportNetworkUuid2), mapper.readValue(startMessage2.getPayload(), String.class));
            assertEquals("second_variant_id", startMessage2.getHeaders().get(NotificationService.HEADER_VARIANT_ID));

            Message<byte[]> successMessage2 = output.receive(1000, NETWORK_EXPORT_FINISHED);
            assertNotNull(successMessage2);

            // takes the iidm.export.xml.indent param into account
            UUID exportNetworkUuid3 = UUID.randomUUID();
            Map<String, Object> exportParams = new HashMap<>();
            exportParams.put("iidm.export.xml.indent", "false");

            mvc.perform(post("/v1/networks/{networkUuid}/export/{format}", exportNetworkUuid3, "XIIDM")
                            .param("variantId", "second_variant_id")
                            .param("receiver", receiver)
                            .contentType(MediaType.APPLICATION_JSON_VALUE)
                            .content(new ObjectMapper().writeValueAsString(exportParams)))
                    .andExpect(status().isOk())
                    .andReturn();

            Message<byte[]> startMessage3 = output.receive(1000, NETWORK_EXPORT_START);
            assertNotNull(startMessage3);
            assertEquals(String.valueOf(exportNetworkUuid3), mapper.readValue(startMessage3.getPayload(), String.class));
            Map<String, Object> receivedParams = (Map<String, Object>) startMessage3.getHeaders().get(NotificationService.HEADER_EXPORT_PARAMETERS);
            assertNotNull(receivedParams);
            assertEquals("false", receivedParams.get("iidm.export.xml.indent"));

            Message<byte[]> successMessage3 = output.receive(1000, NETWORK_EXPORT_FINISHED);
            assertNotNull(successMessage3);

            //with fileName
            UUID exportNetworkUuid4 = UUID.randomUUID();
            String fileName = "studyName_Root";
            mvc.perform(post("/v1/networks/{networkUuid}/export/{format}?fileName=" + fileName, exportNetworkUuid4, "XIIDM")
                            .param("variantId", "second_variant_id")
                            .param("userId", "user-id"))
                    .andExpect(status().isOk())
                    .andReturn();

            Message<byte[]> startMessage4 = output.receive(1000, NETWORK_EXPORT_START);
            assertNotNull(startMessage4);
            assertEquals(String.valueOf(exportNetworkUuid4), mapper.readValue(startMessage4.getPayload(), String.class));
            assertEquals(fileName, startMessage4.getHeaders().get(NotificationService.HEADER_FILE_NAME));

            Message<byte[]> successMessage4 = output.receive(1000, NETWORK_EXPORT_FINISHED);
            assertNotNull(successMessage4);

            // nonexistent variantId
            UUID exportNetworkUuid5 = UUID.randomUUID();
            mvc.perform(post("/v1/networks/{networkUuid}/export/{format}", exportNetworkUuid5, "XIIDM")
                            .param("variantId", "unknown_variant_id")
                            .param("receiver", receiver))
                    .andExpect(status().isOk())
                    .andReturn();

            Message<byte[]> startMessage5 = output.receive(1000, NETWORK_EXPORT_START);
            assertNotNull(startMessage5);
            assertEquals("unknown_variant_id", startMessage5.getHeaders().get(NotificationService.HEADER_VARIANT_ID));

            // the consumer throws so the message is dead-lettered and no finished notification is emitted
            assertNull(output.receive(1000, NETWORK_EXPORT_FINISHED));
            assertDeadLettered(startMessage5, NotificationService.HEADER_EXPORT_UUID);

            // nonexistent format
            UUID exportNetworkUuid6 = UUID.randomUUID();
            mvc.perform(post("/v1/networks/{networkUuid}/export/{format}", exportNetworkUuid6, "JPEG")
                            .param("variantId", "second_variant_id")
                            .param("userId", "user-id"))
                    .andExpect(status().isOk())
                    .andReturn();

            Message<byte[]> startMessage6 = output.receive(1000, NETWORK_EXPORT_START);
            assertNotNull(startMessage6);
            assertEquals("JPEG", startMessage6.getHeaders().get(NotificationService.HEADER_FORMAT));

            // the consumer throws so the message is dead-lettered and no finished notification is emitted
            assertNull(output.receive(1000, NETWORK_EXPORT_FINISHED));
            assertDeadLettered(startMessage6, NotificationService.HEADER_EXPORT_UUID);

            UUID networkUuid = UUID.fromString("f3a85c9b-9594-4e55-8ec7-07ea965d24eb");
            networkConversionService.deleteAllEquipmentInfosByNetworkUuid(networkUuid);
            List<EquipmentInfos> infos = networkConversionService.getAllEquipmentInfos(networkUuid);
            assertTrue(infos.isEmpty());

            mvc.perform(head("/v1/networks/{networkUuid}/indexed-equipments", notFoundNetworkUuid.toString())).andExpect(status().isNotFound()).andReturn();

            mvc.perform(head("/v1/networks/{networkUuid}/indexed-equipments", networkUuid.toString())).andExpect(status().isNoContent()).andReturn();

            mvc.perform(post("/v1/networks/{networkUuid}/reindex-all", networkUuid.toString()))
                .andExpect(status().isOk())
                .andReturn();
            infos = networkConversionService.getAllEquipmentInfos(networkUuid);
            // exclude switch, bus bar section and bus since it is not indexed
            assertEquals(74, infos.size());
            assertTrue(infos.stream().allMatch(equipmentInfos -> TYPES_FOR_INDEXING.contains(getExtendedIdentifiableType(equipmentInfos))));

            mvc.perform(head("/v1/networks/{networkUuid}/indexed-equipments", networkUuid.toString()))
                .andExpect(status().isOk())
                .andReturn();

            given(caseServerRest.get()
                    .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                    .retrieve()
                    .body(CaseInfos.class))
                .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase", "XIIDM"));

            // test get case import parameters
            mvcResult = mvc.perform(get("/v1/cases/{caseUuid}/import-parameters", caseUuid))
                .andExpect(status().isOk())
                .andReturn();

            assertTrue(mvcResult.getResponse().getContentAsString().startsWith("{\"formatName\":\"XIIDM\",\"parameters\":"));

            // sync import with import parameters
            Map<String, Object> importParameters = new HashMap<>();
            importParameters.put("randomImportParameters", "randomImportValue");

            mvc.perform(post("/v1/networks")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(importParameters))
                    .param("caseUuid", caseUuid)
                    .param("variantId", "import_params_variant_id")
                    .param("reportUuid", UUID.randomUUID().toString())
                    .param("isAsyncRun", "false")
                    .param("caseFormat", "XIIDM"))
                    .andExpect(status().isOk());

            Properties expectedImportProperties = new Properties();
            expectedImportProperties.put("randomImportParameters", "randomImportValue");
            verify(xiidmImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), eq(expectedImportProperties), any(ReportNode.class));

            // test without report
            mvc.perform(post("/v1/networks")
                            .param("caseUuid", caseUuid)
                            .param("isAsyncRun", "false")
                            .param("caseFormat", "XIIDM"))
                    .andExpect(status().isOk());

            // test without report and with an error at flush
            doThrow(NetworkConversionException.createFailedNetworkSaving(networkUuid, NetworkConversionException.createEquipmentTypeUnknown("?")))
                    .when(networkStoreClient).flush(network);
            mvc.perform(post("/v1/networks")
                            .param("caseUuid", caseUuid)
                            .param("isAsyncRun", "false")
                            .param("caseFormat", "XIIDM"))
                    .andExpect(status().isInternalServerError());
        }
    }

    private static IdentifiableType getExtendedIdentifiableType(EquipmentInfos equipmentInfos) {
        String type = equipmentInfos.getType();
        if ("HVDC_LINE_VSC".equals(type) || "HVDC_LINE_LCC".equals(type)) {
            return IdentifiableType.HVDC_LINE;
        }
        if ("VSC_CONVERTER_STATION".equals(type) || "LCC_CONVERTER_STATION".equals(type)) {
            return IdentifiableType.HVDC_CONVERTER_STATION;
        }
        return IdentifiableType.valueOf(type);
    }

    @Test
    void testAsyncImport() throws Exception {
        ReadOnlyDataSource dataSource = new ResourceDataSource("testCase",
                new ResourceSet("", "testCase.xiidm"));
        Network network = new XMLImporter().importData(dataSource, new NetworkFactoryImpl(), null);
        UUID randomUuid = UUID.fromString("78e13f90-f351-4c2e-a383-2ad08dd5f8fb");
        String caseUuid = UUID.randomUUID().toString();
        String receiver = "test receiver";
        given(networkStoreClient.getNetworkUuid(network)).willReturn(randomUuid);
        doReturn(network).when(xiidmImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));

        given(caseServerRest.get()
            .uri(eq("/v1/cases/" + caseUuid + "/infos"))
            .retrieve()
            .body(CaseInfos.class))
            .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase", "XIIDM"));

        given(caseServerRest.get()
            .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(UUID.fromString(caseUuid)))
            .retrieve()
            .body(String.class))
            .willReturn("testCase");

        Map<String, Object> importParameters = new HashMap<>();
        importParameters.put("iidm.import.xml.with-automation-systems", false);

        mvc.perform(post("/v1/networks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(importParameters))
                .param("caseUuid", caseUuid)
                .param("variantId", "async_variant_id")
                .param("reportUuid", UUID.randomUUID().toString())
                .param("receiver", receiver)
                .param("caseFormat", "XIIDM"))
                .andExpect(status().isOk());

        Message<byte[]> message = output.receive(1000, "case.import.succeeded");
        assertEquals(randomUuid.toString(), message.getHeaders().get(NotificationService.HEADER_NETWORK_UUID));
        assertEquals(receiver, message.getHeaders().get(NotificationService.HEADER_RECEIVER));
        assertEquals("20140116_0830_2D4_UX1_pst", message.getHeaders().get(NotificationService.HEADER_NETWORK_ID));

        Map<String, Object> expectedParams = new HashMap<>();
        Importer.find("XIIDM").getParameters().stream().forEach(parameter -> expectedParams.put(parameter.getName(), parameter.getDefaultValue()));
        expectedParams.put("iidm.import.xml.with-automation-systems", false);
        assertEquals(expectedParams, message.getHeaders().get(NotificationService.HEADER_IMPORT_PARAMETERS));

        assertImporterSelectedByFormatOnly();
    }

    @Test
    void testImportWithUnknownFormat() {
        UUID caseUuid = UUID.fromString("47b85a5c-44ec-4afc-9f7e-29e63368e83d");

        NetworkConversionException exception = assertThrows(NetworkConversionException.class,
                () -> networkConversionService.importCase(caseUuid, null, null, "UNKNOWN_FORMAT", EMPTY_PARAMETERS));
        assertTrue(exception.getMessage().contains(String.format("No importer found for format 'UNKNOWN_FORMAT' (case '%s')", caseUuid)));

        assertImporterSelectedByFormatOnly();
        verify(xiidmImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
        verify(cgmesImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
        verify(networkStoreClient, never()).flush(any(Network.class));
    }

    private void assertImporterSelectedByFormatOnly() {
        verify(xiidmImporter, never()).exists(any(ReadOnlyDataSource.class));
        verify(cgmesImporter, never()).exists(any(ReadOnlyDataSource.class));
    }

    @Test
    void testFailedAsyncImport() throws Exception {
        ReadOnlyDataSource dataSource = new ResourceDataSource("testCase",
                new ResourceSet("", "testCase.xiidm"));
        Network network = new XMLImporter().importData(dataSource, new NetworkFactoryImpl(), null);
        UUID randomUuid = UUID.fromString("78e13f90-f351-4c2e-a383-2ad08dd5f8fb");
        String caseUuid = UUID.randomUUID().toString();
        String receiver = "test receiver";
        given(networkStoreClient.getNetworkUuid(network)).willReturn(randomUuid);
        doThrow(new NullPointerException(IMPORT_CASE_ERROR_MESSAGE)).when(xiidmImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));

        given(caseServerRest.get()
                    .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                    .retrieve()
                    .body(CaseInfos.class))
                .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase", "XIIDM"));

        given(caseServerRest.get()
                    .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(UUID.fromString(caseUuid)))
                    .retrieve()
                    .body(String.class))
                .willReturn("testCase");

        Map<String, Object> importParameters = new HashMap<>();
        importParameters.put("randomImportParameters", "randomImportValue");

        mvc.perform(post("/v1/networks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(importParameters))
                .param("caseUuid", caseUuid)
                .param("variantId", "async_failure_variant_id")
                .param("reportUuid", UUID.randomUUID().toString())
                .param("receiver", receiver)
                .param("caseFormat", "XIIDM"))
                .andExpect(status().isOk());

        Message<byte[]> message = output.receive(1000, "case.import.start");
        assertEquals(receiver, message.getHeaders().get(NotificationService.HEADER_RECEIVER));

        // the consumer throws so the message is dead-lettered and no succeeded notification is emitted
        assertNull(output.receive(1000, "case.import.succeeded"));
        NetworkConversionException importException = assertDeadLettered(message, NotificationService.HEADER_VARIANT_ID);
        assertTrue(PowsyblWsProblemDetail.fromBytes(importException.getMessage().getBytes(StandardCharsets.UTF_8))
                .getDetail().contains(IMPORT_CASE_ERROR_MESSAGE));
    }

    @Test
    void testCgmesCaseDataSource() throws Exception {
        UUID caseUuid = UUID.fromString("47b85a5c-44ec-4afc-9f7e-29e63368e83d");
        List<BoundaryInfos> boundaries = new ArrayList<>();
        String eqbdContent = "fake content of eqbd boundary";
        String tpbdContent = "fake content of tpbd boundary";

        boundaries.add(new BoundaryInfos("urn:uuid:f1582c44-d9e2-4ea0-afdc-dba189ab4358", "20201121T0000Z__ENTSOE_EQBD_003.xml", eqbdContent));
        boundaries.add(new BoundaryInfos("urn:uuid:3e3f7738-aab9-4284-a965-71d5cd151f71", "20201205T1000Z__ENTSOE_TPBD_004.xml", tpbdContent));

        byte[] sshContent = Files.readAllBytes(Paths.get(Objects.requireNonNull(getClass().getClassLoader().getResource("20210326T0930Z_1D_BE_SSH_6.xml")).toURI()));

        CgmesCaseDataSourceClient client = new CgmesCaseDataSourceClient(caseServerRest, caseUuid, boundaries);

        given(caseServerRest.get()
            .uri(eq("/v1/cases/" + caseUuid + "/datasource?fileName=20210326T0930Z_1D_BE_SSH_6.xml"))
            .retrieve()
            .toEntity(Resource.class))
            .willReturn(ResponseEntity.ok(new InputStreamResource(new ByteArrayInputStream(sshContent))));

        InputStream input = client.newInputStream("20210326T0930Z_1D_BE_SSH_6.xml");
        assertArrayEquals(sshContent, org.apache.commons.io.IOUtils.toByteArray(input));

        input = client.newInputStream("20210326T0000Z__ENTSOE_EQBD_101.xml");
        assertArrayEquals(eqbdContent.getBytes(StandardCharsets.UTF_8), org.apache.commons.io.IOUtils.toByteArray(input));

        input = client.newInputStream("20210326T0000Z__ENTSOE_TPBD_6.xml");
        assertArrayEquals(tpbdContent.getBytes(StandardCharsets.UTF_8), org.apache.commons.io.IOUtils.toByteArray(input));

        final CgmesCaseDataSourceClient client2 = new CgmesCaseDataSourceClient(caseServerRest, caseUuid, Collections.emptyList());
        assertThrows(PowsyblException.class, () -> client2.newInputStream("20210326T0000Z__ENTSOE_EQBD_101.xml"));
    }

    @Test
    void testImportCgmesCase() throws Exception {
        UUID caseUuid = UUID.fromString("47b85a5c-44ec-4afc-9f7e-29e63368e83d");
        UUID networkUuid = UUID.fromString("7928181c-7977-4592-ba19-88027e4254e7");

        List<BoundaryInfos> boundaries = new ArrayList<>();
        String eqbdContent = "fake content of eqbd boundary";
        String tpbdContent = "fake content of tpbd boundary";
        boundaries.add(new BoundaryInfos("urn:uuid:f1582c44-d9e2-4ea0-afdc-dba189ab4358", "20201121T0000Z__ENTSOE_EQBD_003.xml", eqbdContent));
        boundaries.add(new BoundaryInfos("urn:uuid:3e3f7738-aab9-4284-a965-71d5cd151f71", "20201205T1000Z__ENTSOE_TPBD_004.xml", tpbdContent));

        Network network = new CgmesImport().importData(CgmesConformity1Catalog.microGridBaseCaseBE().dataSource(), new NetworkFactoryImpl(), null);

        doReturn(network).when(cgmesImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));
        given(networkStoreClient.getNetworkUuid(network)).willReturn(networkUuid);

        given(caseServerRest.get()
                    .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(caseUuid))
                    .retrieve()
                    .body(String.class))
                .willReturn("testCase");

        given(caseServerRest.get()
                    .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                    .retrieve()
                    .body(CaseInfos.class))
                .willReturn(new CaseInfos(caseUuid, "testCase", "XIIDM"));

        MvcResult mvcResult = mvc.perform(post("/v1/networks/cgmes")
                .param("caseUuid", caseUuid.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(boundaries)))
                .andExpect(status().isOk())
                .andReturn();

        assertEquals("{\"networkUuid\":\"" + networkUuid + "\",\"networkId\":\"urn:uuid:d400c631-75a0-4c30-8aed-832b0d282e73\"}",
                mvcResult.getResponse().getContentAsString());

        mvcResult = mvc.perform(post("/v1/networks/cgmes")
                .param("caseUuid", caseUuid.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(Collections.emptyList())))
                .andExpect(status().isOk())
                .andReturn();

        assertEquals("{\"networkUuid\":\"" + networkUuid + "\",\"networkId\":\"urn:uuid:d400c631-75a0-4c30-8aed-832b0d282e73\"}",
                mvcResult.getResponse().getContentAsString());

        // both the "with boundaries" and "without boundaries" paths use the CGMES importer directly
        assertImporterSelectedByFormatOnly();
        verify(cgmesImporter, times(2)).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));
        verify(xiidmImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
        verify(networkStoreClient, times(2)).flush(network);
    }

    @Test
    void testSendReport() throws Exception {
        UUID caseUuid = UUID.fromString("47b85a5c-44ec-4afc-9f7e-29e63368e83d");
        UUID networkUuid = UUID.fromString("7928181c-7977-4592-ba19-88027e4254e7");
        UUID reportUuid = UUID.fromString("11111111-7977-4592-ba19-88027e4254e7");
        networkConversionService.setReportServerRest(reportServerRest);

        Network network = new CgmesImport().importData(CgmesConformity1Catalog.microGridBaseCaseBE().dataSource(), new NetworkFactoryImpl(), null);

        doAnswer((Answer<Network>) invocationOnMock -> {
            var reportNode = invocationOnMock.getArgument(3, ReportNode.class);
            reportNode.newReportNode()
                    .withMessageTemplate("test")
                    .add();
            return network;
        }).when(cgmesImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));
        given(networkStoreClient.getNetworkUuid(network)).willReturn(networkUuid);

        given(reportServerRest.put()
                    .uri(eq("/v1/reports/" + reportUuid))
                    .contentType(eq(MediaType.APPLICATION_JSON))
                    .body(any(String.class))
                    .retrieve()
                    .toEntity(ReportNode.class))
                .willReturn(new ResponseEntity<>(HttpStatus.OK));

        given(caseServerRest.get()
            .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(caseUuid))
            .retrieve()
            .body(String.class))
            .willReturn("testCase");

        given(caseServerRest.get()
            .uri(eq("/v1/cases/" + caseUuid + "/infos"))
            .retrieve()
            .body(CaseInfos.class))
            .willReturn(new CaseInfos(caseUuid, "testCase", "XIIDM"));

        MvcResult mvcResult = mvc.perform(post("/v1/networks")
            .param("caseUuid", caseUuid.toString())
            .param("reportUuid", reportUuid.toString())
            .param("isAsyncRun", "false")
            .param("caseFormat", "CGMES"))
            .andExpect(status().isOk())
            .andReturn();

        verify(networkStoreClient).flush(network);
        assertImporterSelectedByFormatOnly();
        assertEquals("{\"networkUuid\":\"" + networkUuid + "\",\"networkId\":\"urn:uuid:d400c631-75a0-4c30-8aed-832b0d282e73\"}",
                mvcResult.getResponse().getContentAsString());
    }

    @Test
    void testImportWithError() {
        UUID caseUuid = UUID.fromString("47b85a5c-44ec-4afc-9f7e-29e63368e83d");
        UUID networkUuid = UUID.fromString("7928181c-7977-4592-ba19-88027e4254e7");
        UUID reportUuid = UUID.fromString("11111111-7977-4592-ba19-88027e4254e7");
        networkConversionService.setReportServerRest(reportServerRest);

        given(caseServerRest.get()
            .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(caseUuid))
            .retrieve()
            .body(String.class))
            .willReturn("testCase");

        Network network = createNetwork("test");
        doThrow(NetworkConversionException.createFailedNetworkSaving(networkUuid, NetworkConversionException.createEquipmentTypeUnknown(NetworkImpl.class.getSimpleName())))
                .when(xiidmImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));
        given(networkStoreClient.getNetworkUuid(network)).willReturn(networkUuid);

        given(reportServerRest.put()
                    .uri(eq("/v1/reports/" + reportUuid))
                    .contentType(eq(MediaType.APPLICATION_JSON))
                    .body(any(String.class))
                    .retrieve()
                    .toEntity(ReportNode.class))
                .willReturn(new ResponseEntity<>(HttpStatus.OK));

        given(caseServerRest.get()
            .uri(eq("/v1/cases/" + caseUuid + "/infos"))
            .retrieve()
            .body(CaseInfos.class))
            .willReturn(new CaseInfos(caseUuid, "testCase", "XIIDM"));

        String message = assertThrows(NetworkConversionException.class, () -> networkConversionService.importCase(caseUuid, null, reportUuid, "XIIDM", EMPTY_PARAMETERS)).getMessage();
        assertTrue(message.contains(String.format("The save of network '%s' has failed", networkUuid)));
    }

    @Test
    void testFlushNetworkWithError() {
        UUID caseUuid = UUID.fromString("47b85a5c-44ec-4afc-9f7e-29e63368e83d");
        UUID networkUuid = UUID.fromString("7928181c-7977-4592-ba19-88027e4254e7");
        UUID reportUuid = UUID.fromString("11111111-7977-4592-ba19-88027e4254e7");
        networkConversionService.setReportServerRest(reportServerRest);

        Network network = createNetwork("test");
        doReturn(network).when(xiidmImporter).importData(any(ReadOnlyDataSource.class), eq(networkFactory), any(Properties.class), any(ReportNode.class));
        doThrow(NetworkConversionException.createFailedNetworkSaving(networkUuid, NetworkConversionException.createEquipmentTypeUnknown(NetworkImpl.class.getSimpleName())))
                .when(networkStoreClient).flush(network);
        given(networkStoreClient.getNetworkUuid(network)).willReturn(networkUuid);

        given(reportServerRest.put()
                    .uri(eq("/v1/reports/" + reportUuid))
                    .contentType(eq(MediaType.APPLICATION_JSON))
                    .body(any(String.class))
                    .retrieve()
                    .toEntity(ReportNode.class))
                .willReturn(new ResponseEntity<>(HttpStatus.OK));

        given(reportServerRest.delete()
                    .uri(eq("/v1/reports/" + reportUuid))
                    .retrieve()
                    .toBodilessEntity())
                .willReturn(new ResponseEntity<>(HttpStatus.OK));

        given(caseServerRest.get()
            .uri(eq("/v1/cases/{caseUuid}/datasource/baseName"), eq(caseUuid))
            .retrieve()
            .body(String.class))
            .willReturn("testCase");

        given(caseServerRest.get()
            .uri(eq("/v1/cases/" + caseUuid + "/infos"))
            .retrieve()
            .body(CaseInfos.class))
            .willReturn(new CaseInfos(caseUuid, "testCase", "XIIDM"));

        String message = assertThrows(NetworkConversionException.class, () -> networkConversionService.importCase(caseUuid, null, reportUuid, "XIIDM", EMPTY_PARAMETERS)).getMessage();
        assertTrue(message.contains(String.format("The save of network '%s' has failed", networkUuid)));
    }

    @Test
    void testReindexAllVariants() {
        Network network = createNetwork("test");
        network.getVariantManager().cloneVariant(VariantManagerConstants.INITIAL_VARIANT_ID, "first_variant_id");
        network.getVariantManager().setWorkingVariant("first_variant_id");
        network.getLoad("testLOAD").remove();
        network.getVoltageLevel("testVLLOAD").newLoad()
                .setId("newLoad")
                .setBus("testNLOAD")
                .setConnectableBus("testNLOAD")
                .setP0(600.0)
                .setQ0(200.0)
                .add();
        network.getVariantManager().cloneVariant("first_variant_id", "second_variant_id");
        network.getVariantManager().setWorkingVariant("second_variant_id");
        network.getTwoWindingsTransformer("testNGEN_NHV1").setName("test1");
        network.getGenerator("testGEN").setMaxP(12.36);
        network.getVariantManager().cloneVariant("second_variant_id", "third_variant_id");
        network.getVariantManager().setWorkingVariant("third_variant_id");
        network.getSubstation("testP1").setName("newName");
        network.getVariantManager().setWorkingVariant(VariantManagerConstants.INITIAL_VARIANT_ID);

        UUID networkUuid = UUID.fromString("78e13f90-f351-4c2e-a383-2ad08dd5f8fb");
        given(networkStoreClient.getNetwork(networkUuid, PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW)).willReturn(network);

        networkConversionService.reindexAllEquipments(networkUuid);
        // Initial variant has 12 indexed elements (no switches, bbs, bus)
        List<EquipmentInfos> equipmentInfos = networkConversionService.getAllEquipmentInfosByNetworkUuidAndVariantId(networkUuid, VariantManagerConstants.INITIAL_VARIANT_ID);
        List<TombstonedEquipmentInfos> tombstonedEquipmentInfos = networkConversionService.getAllTombstonedEquipmentInfosByNetworkUuidAndVariantId(networkUuid,
                VariantManagerConstants.INITIAL_VARIANT_ID);
        assertEquals(12, equipmentInfos.size());
        assertTrue(equipmentInfos.stream()
                .allMatch(equipments -> TYPES_FOR_INDEXING.contains(getExtendedIdentifiableType(equipments))));
        assertEquals(0, tombstonedEquipmentInfos.size());
        // Removed 1 load, added 1 load
        equipmentInfos = networkConversionService.getAllEquipmentInfosByNetworkUuidAndVariantId(networkUuid, "first_variant_id");
        tombstonedEquipmentInfos = networkConversionService.getAllTombstonedEquipmentInfosByNetworkUuidAndVariantId(networkUuid, "first_variant_id");
        assertEquals(1, equipmentInfos.size());
        assertTrue(equipmentInfos.stream()
                .allMatch(equipments -> TYPES_FOR_INDEXING.contains(getExtendedIdentifiableType(equipments))));
        assertEquals(1, tombstonedEquipmentInfos.size());
        // Rename 2WT and change unindexed generator attribute (with additional changes from previous variant)
        equipmentInfos = networkConversionService.getAllEquipmentInfosByNetworkUuidAndVariantId(networkUuid, "second_variant_id");
        tombstonedEquipmentInfos = networkConversionService.getAllTombstonedEquipmentInfosByNetworkUuidAndVariantId(networkUuid, "second_variant_id");
        assertEquals(2, equipmentInfos.size());
        assertTrue(equipmentInfos.stream()
                .allMatch(equipments -> TYPES_FOR_INDEXING.contains(getExtendedIdentifiableType(equipments))));
        assertEquals(1, tombstonedEquipmentInfos.size());
        // Rename substation changes all equipment infos of equipments contained in the substation
        equipmentInfos = networkConversionService.getAllEquipmentInfosByNetworkUuidAndVariantId(networkUuid, "third_variant_id");
        tombstonedEquipmentInfos = networkConversionService.getAllTombstonedEquipmentInfosByNetworkUuidAndVariantId(networkUuid, "third_variant_id");
        assertEquals(8, equipmentInfos.size());
        assertTrue(equipmentInfos.stream()
                .allMatch(equipments -> TYPES_FOR_INDEXING.contains(getExtendedIdentifiableType(equipments))));
        assertEquals(1, tombstonedEquipmentInfos.size());
    }

    @Test
    void testReindexThrows() {
        UUID networkUuid = UUID.fromString("78e13f90-f351-4c2e-a383-2ad08dd5f8fb");
        given(networkStoreClient.getNetwork(networkUuid, PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW)).willThrow(new PowsyblException("Network not found"));
        NetworkConversionException e = assertThrows(NetworkConversionException.class, () -> networkConversionService.reindexAllEquipments(networkUuid));
        assertEquals("Reindex of network '" + networkUuid + "' has failed", e.getMessage());
    }

    @Test
    void testExportEndpoint() throws Exception {
        try (InputStream inputStream = getClass().getResourceAsStream("/testCase.xiidm")) {
            assertNotNull(inputStream);
            byte[] networkByte = inputStream.readAllBytes();
            String caseUuid = UUID.randomUUID().toString();
            UUID randomUuid = UUID.fromString("78e13f90-f351-4c2e-a383-2ad08dd5f8fb");

            given(caseServerRest.get()
                .uri(any(String.class))
                .retrieve()
                .toEntity(Resource.class))
                .willAnswer(invocation -> ResponseEntity.ok(new InputStreamResource(new ByteArrayInputStream(networkByte))));

            // test convert format
            String path = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/list")
                .queryParam("regex", "(?i)^.*\\.(XML|ZIP)$")
                .buildAndExpand(caseUuid)
                .toUriString();
            given(caseServerRest.get()
                .uri(eq(path))
                .retrieve()
                .toEntity(any(ParameterizedTypeReference.class)))
                .willReturn(ResponseEntity.ok(Collections.emptySet()));

            String path2 = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/exists?fileName=testCase.xiidm")
                .buildAndExpand(caseUuid)
                .toUriString();
            given(caseServerRest.get()
                .uri(eq(path2))
                .retrieve()
                .toEntity(Boolean.class))
                .willReturn(ResponseEntity.ok(true));

            mockCaseExist("txt", caseUuid, false);
            mockCaseExist("uct", caseUuid, false);
            mockCaseExist("UCT", caseUuid, false);
            mockCaseExist("mat", caseUuid, false);
            mockCaseExist("biidm", caseUuid, false);
            mockCaseExist("bin", caseUuid, false);
            mockCaseExist("jiidm", caseUuid, false);
            mockCaseExist("json", caseUuid, false);
            mockCaseExist("xiidm", caseUuid, true);
            mockCaseExist("iidm", caseUuid, true);
            mockCaseExist("xml", caseUuid, true);
            mockCaseExist("csv", "_mapping", caseUuid, false);

            given(caseServerRest.get()
                .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                .retrieve()
                .body(CaseInfos.class))
                .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase", "XIIDM"));

            ArgumentCaptor<Path> filePathCaptor = ArgumentCaptor.forClass(Path.class);
            ArgumentCaptor<String> s3KeyCaptor = ArgumentCaptor.forClass(String.class);

            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doAnswer(invocation -> {
                Path uploadedFilePath = invocation.getArgument(0);
                baos.write(Files.readAllBytes(uploadedFilePath));
                return null;
            }).when(networkConversionService).uploadFile(filePathCaptor.capture(), s3KeyCaptor.capture());
            // convert to iidm (zip compression)
            MvcResult result = mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "XIIDM")
                    .param("fileName", "testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();
            UUID exportUuid = mapper.readValue(result.getResponse().getContentAsString(), UUID.class);
            assertTrue(filePathCaptor.getValue().toString().matches("/tmp/export_\\d+/testCase\\.xiidm\\.zip"));
            assertEquals("network_exports/" + exportUuid + "/" + "testCase.xiidm.zip", s3KeyCaptor.getValue());

            String responseBody = result.getResponse().getContentAsString();
            assertFalse(responseBody.isEmpty());
            Message<byte[]> startMessage1 = output.receive(1000, CASE_EXPORT_START);
            assertEquals(caseUuid, mapper.readValue(startMessage1.getPayload(), String.class));
            assertEquals("XIIDM", startMessage1.getHeaders().get(NotificationService.HEADER_FORMAT));
            assertEquals(CompressionType.ZIP.name(), startMessage1.getHeaders().get(NotificationService.HEADER_COMPRESSION));
            assertEquals("testCase", startMessage1.getHeaders().get(NotificationService.HEADER_FILE_NAME));

            Message<byte[]> resultMessage1 = output.receive(1000, CASE_EXPORT_FINISHED);

            doAnswer(invocation -> {
                Path uploadedFilePath = invocation.getArgument(0);
                baos.write(Files.readAllBytes(uploadedFilePath));
                return null;
            }).when(networkConversionService).uploadFile(any(Path.class), anyString());

            // convert to biidm
            mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "BIIDM")
                    .param("fileName", "testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            Message<byte[]> startMessage2 = output.receive(1000, CASE_EXPORT_START);
            assertEquals(caseUuid, mapper.readValue(startMessage2.getPayload(), String.class));
            assertEquals("BIIDM", startMessage2.getHeaders().get(NotificationService.HEADER_FORMAT));

            Message<byte[]> resultMessage2 = output.receive(1000, CASE_EXPORT_FINISHED);

            // fail because case not found
            mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", randomUuid, "BIIDM")
                    .param("fileName", "testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            Message<byte[]> startMessage3 = output.receive(1000, CASE_EXPORT_START);
            assertEquals("BIIDM", startMessage3.getHeaders().get(NotificationService.HEADER_FORMAT));

            // the consumer throws so the message is dead-lettered and no finished notification is emitted
            assertNull(output.receive(1000, CASE_EXPORT_FINISHED));
            assertDeadLettered(startMessage3, NotificationService.HEADER_EXPORT_UUID);

            // fail because network format does not exist
            mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "JPEG")
                    .param("fileName", "testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            Message<byte[]> startMessage4 = output.receive(1000, CASE_EXPORT_START);
            assertEquals("JPEG", startMessage4.getHeaders().get(NotificationService.HEADER_FORMAT));

            // the consumer throws so the message is dead-lettered and no finished notification is emitted
            assertNull(output.receive(1000, CASE_EXPORT_FINISHED));
            assertDeadLettered(startMessage4, NotificationService.HEADER_EXPORT_UUID);

            // export case with an absolut path as fileName
            mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "XIIDM")
                    .param("fileName", "/tmp/testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            Message<byte[]> startMessage5 = output.receive(1000, CASE_EXPORT_START);
            assertEquals("/tmp/testCase", startMessage5.getHeaders().get(NotificationService.HEADER_FILE_NAME));

            Message<byte[]> resultMessage5 = output.receive(1000, CASE_EXPORT_FINISHED);
            assertNull(testChannelBinder.getLastError());

            // fail because the upload to S3 fails after the export file has been written
            doThrow(new IOException("S3 unavailable")).when(networkConversionService).uploadFile(any(Path.class), anyString());
            mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "XIIDM")
                    .param("fileName", "testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            Message<byte[]> startMessage6 = output.receive(1000, CASE_EXPORT_START);
            assertNotNull(startMessage6);
            assertNull(output.receive(1000, CASE_EXPORT_FINISHED));
            NetworkConversionException uploadException = assertDeadLettered(startMessage6, NotificationService.HEADER_EXPORT_UUID);
            assertInstanceOf(IOException.class, uploadException.getCause());

            // check that no temporary export directory is still present after conversions (including the failed upload)
            List<Path> filesInWorkDir = Files.list(fileSystem.getPath(TMP_DIR)).toList();
            assertTrue(filesInWorkDir.isEmpty());

            assertImporterSelectedByFormatOnly();
            verify(cgmesImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
        }
    }

    @Test
    void testExportEndpointInGzip() throws Exception {
        try (InputStream inputStream = getClass().getResourceAsStream("/testCase.xiidm")) {
            assertNotNull(inputStream);
            byte[] networkByte = inputStream.readAllBytes();
            String caseUuid = UUID.randomUUID().toString();

            given(caseServerRest.get()
                .uri(any(String.class))
                .retrieve()
                .toEntity(Resource.class))
                .willAnswer(invocation -> ResponseEntity.ok(new InputStreamResource(new ByteArrayInputStream(networkByte))));

            // test convert format
            String path = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/list")
                .queryParam("regex", "(?i)^.*\\.(XML|ZIP)$")
                .buildAndExpand(caseUuid)
                .toUriString();
            given(caseServerRest.get()
                .uri(eq(path))
                .retrieve()
                .toEntity(any(ParameterizedTypeReference.class)))
                .willReturn(ResponseEntity.ok(Collections.emptySet()));

            String path2 = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/exists?fileName=testCase.xiidm")
                .buildAndExpand(caseUuid)
                .toUriString();
            given(caseServerRest.get()
                .uri(eq(path2))
                .retrieve()
                .toEntity(Boolean.class))
                .willReturn(ResponseEntity.ok(true));

            mockCaseExist("txt", caseUuid, false);
            mockCaseExist("uct", caseUuid, false);
            mockCaseExist("UCT", caseUuid, false);
            mockCaseExist("mat", caseUuid, false);
            mockCaseExist("biidm", caseUuid, false);
            mockCaseExist("bin", caseUuid, false);
            mockCaseExist("jiidm", caseUuid, false);
            mockCaseExist("json", caseUuid, false);
            mockCaseExist("xiidm", caseUuid, true);
            mockCaseExist("iidm", caseUuid, true);
            mockCaseExist("xml", caseUuid, true);
            mockCaseExist("csv", "_mapping", caseUuid, false);

            given(caseServerRest.get()
                .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                .retrieve()
                .body(CaseInfos.class))
                .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase", "XIIDM"));

            ArgumentCaptor<Path> filePathCaptor = ArgumentCaptor.forClass(Path.class);
            ArgumentCaptor<String> s3KeyCaptor = ArgumentCaptor.forClass(String.class);

            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doAnswer(invocation -> {
                Path uploadedFilePath = invocation.getArgument(0);
                baos.write(Files.readAllBytes(uploadedFilePath));
                return null;
            }).when(networkConversionService).uploadFile(filePathCaptor.capture(), s3KeyCaptor.capture());

            // convert to iidm (in gzip)
            MvcResult result = mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "XIIDM")
                    .param("fileName", "testCase")
                    .param("compression", CompressionType.GZIP.name())
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            UUID exportUuid = mapper.readValue(result.getResponse().getContentAsString(), UUID.class);
            assertTrue(filePathCaptor.getValue().toString().matches("/tmp/export_\\d+/testCase\\.xiidm\\.gz"));
            assertEquals("network_exports/" + exportUuid + "/" + "testCase.xiidm.gz", s3KeyCaptor.getValue());

            String responseBody = result.getResponse().getContentAsString();
            assertFalse(responseBody.isEmpty());

            Message<byte[]> startMessage = output.receive(1000, CASE_EXPORT_START);
            assertEquals(caseUuid, mapper.readValue(startMessage.getPayload(), String.class));
            assertEquals("XIIDM", startMessage.getHeaders().get(NotificationService.HEADER_FORMAT));
            assertEquals(CompressionType.GZIP.name(), startMessage.getHeaders().get(NotificationService.HEADER_COMPRESSION));
            assertEquals("testCase", startMessage.getHeaders().get(NotificationService.HEADER_FILE_NAME));

            Message<byte[]> resultMessage = output.receive(1000, CASE_EXPORT_FINISHED);

            // check that no temporary export directory is still present after conversion
            List<Path> filesInWorkDir = Files.list(fileSystem.getPath(TMP_DIR)).toList();
            assertTrue(filesInWorkDir.isEmpty());

            assertImporterSelectedByFormatOnly();
            verify(cgmesImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
        }
    }

    @Test
    void testConvertToCgmes() throws Exception {
        try (InputStream inputStream = getClass().getResourceAsStream("/fourSubstations_first_variant_id.xiidm")) {
            assertNotNull(inputStream);
            byte[] networkByte = inputStream.readAllBytes();
            String caseUuid = UUID.randomUUID().toString();

            given(caseServerRest.get()
                .uri(any(String.class))
                .retrieve()
                .toEntity(Resource.class))
                .willAnswer(invocation -> ResponseEntity.ok(new InputStreamResource(new ByteArrayInputStream(networkByte))));

            // test convert format
            String path = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/list")
                .queryParam("regex", "(?i)^.*\\.(XML|ZIP)$")
                .buildAndExpand(caseUuid)
                .toUriString();
            given(caseServerRest.get()
                .uri(eq(path))
                .retrieve()
                .toEntity(any(ParameterizedTypeReference.class)))
                .willReturn(ResponseEntity.ok(Collections.emptySet()));

            String path2 = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/exists?fileName=fourSubstations_first_variant_id.xiidm")
                .buildAndExpand(caseUuid)
                .toUriString();
            given(caseServerRest.get()
                .uri(eq(path2))
                .retrieve()
                .toEntity(Boolean.class))
                .willReturn(ResponseEntity.ok(true));

            mockCaseExist("txt", caseUuid, false);
            mockCaseExist("uct", caseUuid, false);
            mockCaseExist("UCT", caseUuid, false);
            mockCaseExist("mat", caseUuid, false);
            mockCaseExist("biidm", caseUuid, false);
            mockCaseExist("bin", caseUuid, false);
            mockCaseExist("jiidm", caseUuid, false);
            mockCaseExist("json", caseUuid, false);
            mockCaseExist("xiidm", caseUuid, true);
            mockCaseExist("iidm", caseUuid, true);
            mockCaseExist("xml", caseUuid, true);
            mockCaseExist("csv", "_mapping", caseUuid, false);

            given(caseServerRest.get()
                .uri(eq("/v1/cases/" + caseUuid + "/infos"))
                .retrieve()
                .body(CaseInfos.class))
                .willReturn(new CaseInfos(UUID.fromString(caseUuid), "testCase", "XIIDM"));

            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doAnswer(invocation -> {
                Path uploadedFilePath = invocation.getArgument(0);
                baos.write(Files.readAllBytes(uploadedFilePath));
                return null;
            }).when(networkConversionService).uploadFile(any(Path.class), anyString());

            // convert to cgmes
            MvcResult result = mvc.perform(post("/v1/cases/{caseUuid}/convert/{format}", caseUuid, "CGMES")
                    .param("fileName", "testCase")
                    .header("userId", "userId")
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("{ \"iidm.export.xml.indent\" : \"false\"}"))
                .andExpect(status().isOk())
                .andReturn();

            UUID exportUuid = mapper.readValue(result.getResponse().getContentAsString(), UUID.class);

            Message<byte[]> startMessage = output.receive(1000, CASE_EXPORT_START);
            assertEquals(caseUuid, mapper.readValue(startMessage.getPayload(), String.class));
            assertEquals("CGMES", startMessage.getHeaders().get(NotificationService.HEADER_FORMAT));
            assertEquals("testCase", startMessage.getHeaders().get(NotificationService.HEADER_FILE_NAME));

            Map<String, Object> receivedParams = (Map<String, Object>) startMessage.getHeaders().get(NotificationService.HEADER_EXPORT_PARAMETERS);
            assertEquals("false", receivedParams.get("iidm.export.xml.indent"));

            Message<byte[]> resultMessage = output.receive(1000, CASE_EXPORT_FINISHED);

            assertEquals(exportUuid.toString(), resultMessage.getHeaders().get(NotificationService.HEADER_EXPORT_UUID, String.class));

            List<String> filenames = new ArrayList<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    filenames.add(entry.getName());
                }
            }
            assertTrue(filenames.containsAll(List.of("testCase_EQ.xml", "testCase_SV.xml", "testCase_SSH.xml", "testCase_TP.xml")));
            assertEquals(exportUuid.toString(), resultMessage.getHeaders().get(NotificationService.HEADER_EXPORT_UUID, String.class));

            assertImporterSelectedByFormatOnly();
            verify(cgmesImporter, never()).importData(any(ReadOnlyDataSource.class), any(NetworkFactory.class), any(Properties.class), any(ReportNode.class));
        }
    }

    @Test
    void testTieLinesAreNotIndexed() throws Exception {
        Network network = Network.create("test", "test");
        Substation s1 = network.newSubstation().setId("S1").add();
        Substation s2 = network.newSubstation().setId("S2").add();
        VoltageLevel vl1 = s1.newVoltageLevel().setId("VL").setNominalV(1f).setTopologyKind(TopologyKind.NODE_BREAKER).add();
        VoltageLevel vl2 = s2.newVoltageLevel().setId("VL2").setNominalV(1f).setTopologyKind(TopologyKind.NODE_BREAKER).add();
        BoundaryLine bl1 = vl1.newBoundaryLine().setId("BL1").setNode(0).setP0(0.0).setQ0(0.0).setR(1.5).setX(13.0).setG(0.0).setB(1e-6).add();
        BoundaryLine bl2 = vl2.newBoundaryLine().setId("BL2").setNode(0).setP0(0.0).setQ0(0.0).setR(1.5).setX(13.0).setG(0.0).setB(1e-6).add();
        network.newTieLine().setId("TL").setBoundaryLine1(bl1.getId()).setBoundaryLine2(bl2.getId()).add();

        UUID networkUuid = UUID.randomUUID();
        given(networkStoreClient.getNetwork(networkUuid, PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW)).willReturn(network);

        mvc.perform(post("/v1/networks/{networkUuid}/reindex-all", networkUuid.toString()))
                .andExpect(status().isOk())
                .andReturn();

        List<EquipmentInfos> infos = networkConversionService.getAllEquipmentInfos(networkUuid);
        assertTrue(infos.stream()
                .noneMatch(equipmentInfos -> equipmentInfos.getType().equals(IdentifiableType.TIE_LINE.name())));
        assertTrue(infos.stream()
                .allMatch(equipmentInfos -> TYPES_FOR_INDEXING.contains(getExtendedIdentifiableType(equipmentInfos))));
    }

    private static Network createNetwork(String prefix) {
        Network network = NetworkFactory.findDefault().createNetwork(prefix + "network", "test");
        Substation p1 = network.newSubstation()
                .setId(prefix + "P1")
                .setCountry(Country.FR)
                .setTso("RTE")
                .setGeographicalTags("A")
                .add();
        Substation p2 = network.newSubstation()
                .setId(prefix + "P2")
                .setCountry(Country.FR)
                .setTso("RTE")
                .setGeographicalTags("B")
                .add();
        VoltageLevel vlgen = p1.newVoltageLevel()
                .setId(prefix + "VLGEN")
                .setNominalV(24.0)
                .setTopologyKind(TopologyKind.BUS_BREAKER)
                .add();
        VoltageLevel vlhv1 = p1.newVoltageLevel()
                .setId(prefix + "VLHV1")
                .setNominalV(380.0)
                .setTopologyKind(TopologyKind.BUS_BREAKER)
                .add();
        VoltageLevel vlhv2 = p2.newVoltageLevel()
                .setId(prefix + "VLHV2")
                .setNominalV(380.0)
                .setTopologyKind(TopologyKind.BUS_BREAKER)
                .add();
        VoltageLevel vlload = p2.newVoltageLevel()
                .setId(prefix + "VLLOAD")
                .setNominalV(150.0)
                .setTopologyKind(TopologyKind.BUS_BREAKER)
                .add();
        Bus ngen = vlgen.getBusBreakerView().newBus()
                .setId(prefix + "NGEN")
                .add();
        Bus nhv1 = vlhv1.getBusBreakerView().newBus()
                .setId(prefix + "NHV1")
                .add();
        Bus nhv2 = vlhv2.getBusBreakerView().newBus()
                .setId(prefix + "NHV2")
                .add();
        Bus nload = vlload.getBusBreakerView().newBus()
                .setId(prefix + "NLOAD")
                .add();
        network.newLine()
                .setId(prefix + "NHV1_NHV2_1")
                .setVoltageLevel1(vlhv1.getId())
                .setBus1(nhv1.getId())
                .setConnectableBus1(nhv1.getId())
                .setVoltageLevel2(vlhv2.getId())
                .setBus2(nhv2.getId())
                .setConnectableBus2(nhv2.getId())
                .setR(3.0)
                .setX(33.0)
                .setG1(0.0)
                .setB1(386E-6 / 2)
                .setG2(0.0)
                .setB2(386E-6 / 2)
                .add();
        network.newLine()
                .setId(prefix + "NHV1_NHV2_2")
                .setVoltageLevel1(vlhv1.getId())
                .setBus1(nhv1.getId())
                .setConnectableBus1(nhv1.getId())
                .setVoltageLevel2(vlhv2.getId())
                .setBus2(nhv2.getId())
                .setConnectableBus2(nhv2.getId())
                .setR(3.0)
                .setX(33.0)
                .setG1(0.0)
                .setB1(386E-6 / 2)
                .setG2(0.0)
                .setB2(386E-6 / 2)
                .add();
        int zb380 = 380 * 380 / 100;
        p1.newTwoWindingsTransformer()
                .setId(prefix + "NGEN_NHV1")
                .setVoltageLevel1(vlgen.getId())
                .setBus1(ngen.getId())
                .setConnectableBus1(ngen.getId())
                .setRatedU1(24.0)
                .setVoltageLevel2(vlhv1.getId())
                .setBus2(nhv1.getId())
                .setConnectableBus2(nhv1.getId())
                .setRatedU2(400.0)
                .setR(0.24 / 1300 * zb380)
                .setX(Math.sqrt(10 * 10 - 0.24 * 0.24) / 1300 * zb380)
                .setG(0.0)
                .setB(0.0)
                .add();
        int zb150 = 150 * 150 / 100;
        TwoWindingsTransformer nhv2Nload = p2.newTwoWindingsTransformer()
                .setId(prefix + "NHV2_NLOAD")
                .setVoltageLevel1(vlhv2.getId())
                .setBus1(nhv2.getId())
                .setConnectableBus1(nhv2.getId())
                .setRatedU1(400.0)
                .setVoltageLevel2(vlload.getId())
                .setBus2(nload.getId())
                .setConnectableBus2(nload.getId())
                .setRatedU2(158.0)
                .setR(0.21 / 1000 * zb150)
                .setX(Math.sqrt(18 * 18 - 0.21 * 0.21) / 1000 * zb150)
                .setG(0.0)
                .setB(0.0)
                .add();
        double a = (158.0 / 150.0) / (400.0 / 380.0);
        nhv2Nload.newRatioTapChanger()
                .beginStep()
                .setRho(0.85f * a)
                .setR(0.0)
                .setX(0.0)
                .setG(0.0)
                .setB(0.0)
                .endStep()
                .beginStep()
                .setRho(a)
                .setR(0.0)
                .setX(0.0)
                .setG(0.0)
                .setB(0.0)
                .endStep()
                .beginStep()
                .setRho(1.15f * a)
                .setR(0.0)
                .setX(0.0)
                .setG(0.0)
                .setB(0.0)
                .endStep()
                .setTapPosition(1)
                .setLoadTapChangingCapabilities(true)
                .setRegulating(true)
                .setTargetV(158.0)
                .setTargetDeadband(0)
                .setRegulationTerminal(nhv2Nload.getTerminal2())
                .add();
        vlload.newLoad()
                .setId(prefix + "LOAD")
                .setBus(nload.getId())
                .setConnectableBus(nload.getId())
                .setP0(600.0)
                .setQ0(200.0)
                .add();
        Generator generator = vlgen.newGenerator()
                .setId(prefix + "GEN")
                .setBus(ngen.getId())
                .setConnectableBus(ngen.getId())
                .setMinP(-9999.99)
                .setMaxP(9999.99)
                .setVoltageRegulatorOn(true)
                .setTargetV(24.5)
                .setTargetP(607.0)
                .setTargetQ(301.0)
                .add();
        generator.newMinMaxReactiveLimits()
                .setMinQ(-9999.99)
                .setMaxQ(9999.99)
                .add();
        return network;
    }

    @Test
    void testDownloadExportFile() throws Exception {
        String exportUuid = UUID.randomUUID().toString();
        String fileContent = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><network>test</network>";
        byte[] fileBytes = fileContent.getBytes(StandardCharsets.UTF_8);
        GetObjectResponse getObjectResponse = GetObjectResponse.builder().contentLength((long) fileBytes.length).build();
        ResponseInputStream<GetObjectResponse> responseInputStream = new ResponseInputStream<>(getObjectResponse, AbortableInputStream.create(new ByteArrayInputStream(fileBytes)));
        given(s3Client.getObject(any(GetObjectRequest.class))).willReturn(responseInputStream);
        S3Object s3Object = S3Object.builder().key(exportUuid).size((long) fileBytes.length).build();
        ListObjectsV2Response listResponse = ListObjectsV2Response.builder().contents(s3Object).build();
        given(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).willReturn(listResponse);

        MvcResult result = mvc.perform(get("/v1/download-file/{exportUuid}", exportUuid))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andReturn();

        byte[] downloadedContent = result.getResponse().getContentAsByteArray();
        assertArrayEquals(fileBytes, downloadedContent);

        // exception case
        reset(s3Client);
        String failedExportUuid = UUID.randomUUID().toString();
        given(s3Client.getObject(any(GetObjectRequest.class))).willThrow(NoSuchKeyException.builder().build());
        given(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).willReturn(listResponse);
        mvc.perform(get("/v1/download-file/{exportUuid}", failedExportUuid)).andExpect(status().isNotFound());
    }

    @Test
    void testCleanupTempDirOnError() throws IOException {
        UUID networkUuid = UUID.randomUUID();
        String variantId = "variantId";
        String fileName = "fileName";
        String format = "XIIDM";
        CompressionType compression = CompressionType.ZIP;
        Path dummyFileToKeep = fileSystem.getPath("/tmp/dummyFile.txt");
        Map<String, Object> formatParameters = Collections.emptyMap();
        Files.createFile(dummyFileToKeep);
        Network dummyNetwork = mock(Network.class, RETURNS_DEEP_STUBS);
        when(networkStoreClient.getNetwork(networkUuid, PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW)).thenReturn(dummyNetwork);
        when(dummyNetwork.getVariantManager().getVariantIds().contains(variantId)).thenReturn(true);

        AtomicReference<DirectoryDataSource> directoryDataSource = new AtomicReference<>();
        doAnswer(invocation -> {
            directoryDataSource.set(invocation.getArgument(2));
            Path directory = directoryDataSource.get().getDirectory();
            assertTrue(Files.exists(directory));
            assertTrue(Files.exists(dummyFileToKeep));
            throw new IOException();
        }).when(dummyNetwork).write(eq(format), any(Properties.class), any(DirectoryDataSource.class));

        Executable executable = () -> networkConversionService.exportNetwork(networkUuid, variantId, fileName, format, compression, formatParameters);

        assertThrowsExactly(NetworkConversionException.class, executable, "Failed to stream network to file");
        assertFalse(Files.exists(directoryDataSource.get().getDirectory()));
        assertTrue(Files.exists(dummyFileToKeep));
        Files.delete(dummyFileToKeep); // Cleanup since it's on the local filesystem
    }

    @Test
    void testConsumeCaseExportStartRethrowsAndCleansUpOnUploadError() throws IOException {
        UUID caseUuid = UUID.randomUUID();
        Path tempDir = Files.createDirectory(fileSystem.getPath(TMP_DIR, "export_case_test"));
        Path tempFile = Files.createFile(tempDir.resolve("testCase.xiidm.zip"));
        doReturn(new ExportNetworkInfos("testCase", tempFile, 1L))
                .when(networkConversionService).exportCase(eq(caseUuid), eq("XIIDM"), eq(CompressionType.ZIP), eq("testCase"), anyMap());
        doThrow(new IOException("S3 unavailable")).when(networkConversionService).uploadFile(any(Path.class), anyString());

        Consumer<Message<UUID>> consumer = networkConversionService.consumeCaseExportStart();
        Message<UUID> message = buildCaseExportStartMessage(caseUuid);

        // the exception must reach the binder so that the message is dead-lettered
        NetworkConversionException exception = assertThrows(NetworkConversionException.class, () -> consumer.accept(message));
        PowsyblWsProblemDetail problemDetail = PowsyblWsProblemDetail.fromBytes(exception.getMessage().getBytes(StandardCharsets.UTF_8));
        assertEquals("network-conversion-server", problemDetail.getServer());
        assertNotNull(problemDetail.getDetail());
        assertTrue(problemDetail.getDetail().contains("S3 unavailable"));
        assertInstanceOf(IOException.class, exception.getCause());

        // no finished notification and the temporary export directory has been removed by the finally block
        assertNull(output.receive(1000, CASE_EXPORT_FINISHED));
        assertFalse(Files.exists(tempDir));
    }

    @Test
    void testConsumeCaseExportStartRethrowsOnExportError() throws IOException {
        UUID caseUuid = UUID.randomUUID();
        doThrow(NetworkConversionException.createFailedCaseExport(new IOException("case not readable")))
                .when(networkConversionService).exportCase(eq(caseUuid), eq("XIIDM"), eq(CompressionType.ZIP), eq("testCase"), anyMap());

        Consumer<Message<UUID>> consumer = networkConversionService.consumeCaseExportStart();
        Message<UUID> message = buildCaseExportStartMessage(caseUuid);

        NetworkConversionException exception = assertThrows(NetworkConversionException.class, () -> consumer.accept(message));
        PowsyblWsProblemDetail problemDetail = PowsyblWsProblemDetail.fromBytes(exception.getMessage().getBytes(StandardCharsets.UTF_8));
        assertEquals("network-conversion-server", problemDetail.getServer());
        assertEquals("Case export failed", problemDetail.getDetail());
        assertInstanceOf(NetworkConversionException.class, exception.getCause());

        verify(networkConversionService, never()).uploadFile(any(Path.class), anyString());
        assertNull(output.receive(1000, CASE_EXPORT_FINISHED));
    }

    private static Message<UUID> buildCaseExportStartMessage(UUID caseUuid) {
        return MessageBuilder.withPayload(caseUuid)
                .setHeader(NotificationService.HEADER_FORMAT, "XIIDM")
                .setHeader(NotificationService.HEADER_COMPRESSION, CompressionType.ZIP.name())
                .setHeader(NotificationService.HEADER_FILE_NAME, "testCase")
                .setHeader(NotificationService.HEADER_USER_ID, "userId")
                .setHeader(NotificationService.HEADER_EXPORT_UUID, UUID.randomUUID().toString())
                .build();
    }

    @Test
    void testConsumeNetworkExportStartRethrowsAndCleansUpOnError() throws IOException {
        Network network = createNetwork("test");
        given(networkStoreClient.getNetwork(any(UUID.class), eq(PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW))).willReturn(network);
        doThrow(new IOException("S3 unavailable")).when(networkConversionService).uploadFile(any(Path.class), anyString());

        Message<UUID> message = MessageBuilder.withPayload(UUID.randomUUID())
                .setHeader(NotificationService.HEADER_FORMAT, "XIIDM")
                .setHeader(NotificationService.HEADER_COMPRESSION, CompressionType.ZIP.name())
                .setHeader(NotificationService.HEADER_RECEIVER, "receiver")
                .setHeader(NotificationService.HEADER_EXPORT_UUID, UUID.randomUUID().toString())
                .build();
        Consumer<Message<UUID>> consumer = networkConversionService.consumeNetworkExportStart();

        // the exception must reach the binder so that the message is dead-lettered
        NetworkConversionException exception = assertThrows(NetworkConversionException.class, () -> consumer.accept(message));
        PowsyblWsProblemDetail problemDetail = PowsyblWsProblemDetail.fromBytes(exception.getMessage().getBytes(StandardCharsets.UTF_8));
        assertEquals("network-conversion-server", problemDetail.getServer());
        assertNotNull(problemDetail.getDetail());
        assertTrue(problemDetail.getDetail().contains("S3 unavailable"));
        assertInstanceOf(IOException.class, exception.getCause());

        // no finished notification and the temporary export directory has been removed
        assertNull(output.receive(1000, NETWORK_EXPORT_FINISHED));
        try (Stream<Path> files = Files.list(fileSystem.getPath(TMP_DIR))) {
            assertTrue(files.toList().isEmpty());
        }
    }

    /**
     * The test binder stores the message rejected by a consumer in {@link TestChannelBinder#getLastError()}:
     * with the rabbit binder ({@code max-attempts: 1} and {@code auto-bind-dlq: true}) this message is the one
     * republished to the {@code *.dlx.dlq} queue.
     * Checks that the start message identified by {@code correlationHeader} has been rejected with a
     * {@link NetworkConversionException} wrapping a {@link PowsyblWsProblemDetail}, then returns this exception.
     */
    private NetworkConversionException assertDeadLettered(Message<byte[]> startMessage, String correlationHeader) throws IOException {
        Message<?> lastError = testChannelBinder.getLastError();
        assertNotNull(lastError, "the start message should have been rejected to the dead letter queue");
        MessagingException messagingException = assertInstanceOf(MessagingException.class, lastError.getPayload());
        assertNotNull(messagingException.getFailedMessage());
        Object expectedCorrelation = startMessage.getHeaders().get(correlationHeader);
        assertNotNull(expectedCorrelation);
        assertEquals(expectedCorrelation, messagingException.getFailedMessage().getHeaders().get(correlationHeader));

        Throwable cause = messagingException;
        while (cause != null && !(cause instanceof NetworkConversionException)) {
            cause = cause.getCause();
        }
        NetworkConversionException exception = assertInstanceOf(NetworkConversionException.class, cause);
        PowsyblWsProblemDetail problemDetail = PowsyblWsProblemDetail.fromBytes(exception.getMessage().getBytes(StandardCharsets.UTF_8));
        assertEquals("network-conversion-server", problemDetail.getServer());

        testChannelBinder.resetLastError();
        return exception;
    }

    private void mockCaseExist(String ext, String caseUuid, boolean returnValue) {
        mockCaseExist(ext, null, caseUuid, returnValue);
    }

    private void mockCaseExist(String ext, String suffix, String caseUuid, boolean returnValue) {
        String path = UriComponentsBuilder.fromPath("/v1/cases/{caseUuid}/datasource/exists")
            .queryParam("suffix", suffix)
            .queryParam("ext", ext)
            .buildAndExpand(caseUuid)
            .toUriString();
        given(caseServerRest.get()
            .uri(eq(path))
            .retrieve()
            .toEntity(Boolean.class))
            .willReturn(ResponseEntity.ok(returnValue));
    }

    private void createStorageDir() throws IOException {
        Path storageRootDirectory = fileSystem.getPath(TMP_DIR);
        if (!Files.exists(storageRootDirectory)) {
            Files.createDirectories(storageRootDirectory);
        }
    }

    private Configuration provideJimfsUnixConfigurationWithPosixFileAttributes() {
        return Configuration.builder(PathType.unix())
                .setRoots("/")
                .setWorkingDirectory(TMP_DIR)
                .setAttributeViews("posix")
                .setSupportedFeatures(Feature.LINKS, Feature.SYMBOLIC_LINKS, Feature.SECURE_DIRECTORY_STREAM, Feature.FILE_CHANNEL)
                .build();
    }
}
