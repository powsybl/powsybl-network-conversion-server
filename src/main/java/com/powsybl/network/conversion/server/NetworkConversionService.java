/**
 * Copyright (c) 2019-2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.network.conversion.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.InjectableValues;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.powsybl.cases.datasource.CaseDataSourceClient;
import com.powsybl.commons.PowsyblException;
import com.powsybl.commons.datasource.DataSourceUtil;
import com.powsybl.commons.datasource.DirectoryDataSource;
import com.powsybl.commons.parameters.ParameterScope;
import com.powsybl.commons.report.ReportNode;
import com.powsybl.commons.report.ReportNodeDeserializer;
import com.powsybl.commons.report.ReportNodeJsonModule;
import com.powsybl.computation.local.LocalComputationManager;
import com.powsybl.iidm.network.*;
import com.powsybl.network.conversion.server.dto.*;
import com.powsybl.network.conversion.server.dto.CompressionType;
import com.powsybl.network.conversion.server.elasticsearch.EquipmentInfosService;
import com.powsybl.network.store.client.NetworkStoreService;
import com.powsybl.network.store.client.PreloadingStrategy;
import com.powsybl.ws.commons.error.PowsyblWsProblemDetail;
import com.powsybl.ws.commons.error.ServerNameProvider;
import com.rabbitmq.client.LongString;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.*;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.powsybl.commons.parameters.ParameterType.STRING_LIST;
import static com.powsybl.network.conversion.server.NetworkConversionConstants.*;
import static com.powsybl.network.conversion.server.NetworkConversionException.createFailedDownloadExportFile;
import static com.powsybl.network.conversion.server.NetworkConversionException.createFailedNetworkReindex;
import static com.powsybl.network.conversion.server.dto.EquipmentInfos.getEquipmentTypeName;

/**
 * @author Abdelsalem Hedhili <abdelsalem.hedhili at rte-france.com>
 * @author Franck Lecuyer <franck.lecuyer at rte-france.com>
 */

@Service
@ComponentScan(basePackageClasses = {NetworkStoreService.class})
@SuppressWarnings("checkstyle:LambdaBodyLength")
public class NetworkConversionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(NetworkConversionService.class);

    public static final Set<IdentifiableType> TYPES_FOR_INDEXING = Set.of(
            IdentifiableType.SUBSTATION,
            IdentifiableType.VOLTAGE_LEVEL,
            IdentifiableType.HVDC_LINE,
            IdentifiableType.LINE,
            IdentifiableType.TWO_WINDINGS_TRANSFORMER,
            IdentifiableType.THREE_WINDINGS_TRANSFORMER,
            IdentifiableType.GENERATOR,
            IdentifiableType.BATTERY,
            IdentifiableType.LOAD,
            IdentifiableType.SHUNT_COMPENSATOR,
            IdentifiableType.BOUNDARY_LINE,
            IdentifiableType.STATIC_VAR_COMPENSATOR,
            IdentifiableType.HVDC_CONVERTER_STATION);

    private FileSystem fileSystem;

    private RestClient caseServerRest;

    private RestClient reportServerRest;

    private final NetworkStoreService networkStoreService;

    private final EquipmentInfosService equipmentInfosService;

    private final NetworkConversionExecutionService networkConversionExecutionService;

    private final NotificationService notificationService;

    private final ImportExportExecutionService importExportExecutionService;
    private final NetworkConversionObserver networkConversionObserver;

    private final ServerNameProvider serverNameProvider;

    private final ObjectMapper objectMapper;

    private final S3Client s3Client;

    private final String bucketName;

    private final String exportRootPath;

    private final ImportersLoader importersLoader;

    public NetworkConversionService(@Value("${powsybl.services.case-server.base-uri:http://case-server/}") String caseServerBaseUri,
                                    @Value("${gridsuite.services.report-server.base-uri:http://report-server}") String reportServerURI,
                                    NetworkStoreService networkStoreService,
                                    EquipmentInfosService equipmentInfosService,
                                    NetworkConversionExecutionService networkConversionExecutionService,
                                    NotificationService notificationService,
                                    NetworkConversionObserver networkConversionObserver,
                                    ServerNameProvider serverNameProvider,
                                    ImportExportExecutionService importExportExecutionService,
                                    RestClient.Builder restClientBuilder,
                                    S3Client s3Client,
                                    ImportersLoader importersLoader,
                                    @Value("${spring.cloud.aws.bucket:ws-bucket}") String bucketName,
                                    @Value("${powsybl-ws.s3.subpath.prefix:}${export-subpath}") String exportRootPath) {
        this.networkStoreService = networkStoreService;
        this.equipmentInfosService = equipmentInfosService;
        this.networkConversionExecutionService = networkConversionExecutionService;
        this.notificationService = notificationService;
        this.networkConversionObserver = networkConversionObserver;
        this.serverNameProvider = serverNameProvider;
        this.importExportExecutionService = importExportExecutionService;
        this.s3Client = s3Client;
        this.bucketName = bucketName;
        this.exportRootPath = exportRootPath;
        this.importersLoader = importersLoader;
        this.fileSystem = FileSystems.getDefault();

        caseServerRest = restClientBuilder
                .baseUrl(caseServerBaseUri)
                .build();

        reportServerRest = restClientBuilder
                .baseUrl(reportServerURI)
                .build();

        objectMapper = Jackson2ObjectMapperBuilder.json().build();
        objectMapper.registerModule(new ReportNodeJsonModule());
        objectMapper.setInjectableValues(new InjectableValues.Std().addValue(ReportNodeDeserializer.DICTIONARY_VALUE_ID, null));
    }

    static EquipmentInfos toEquipmentInfos(Identifiable<?> i, UUID networkUuid, String variantId) {
        return EquipmentInfos.builder()
            .networkUuid(networkUuid)
            .variantId(variantId)
            .id(i.getId())
            .name(i.getNameOrId())
            .type(getEquipmentTypeName(i))
            .voltageLevels(EquipmentInfos.getVoltageLevelsInfos(i))
            .substations(EquipmentInfos.getSubstationsInfos(i))
            .build();
    }

    void importCaseAsynchronously(UUID caseUuid, String variantId, UUID reportUuid, String caseFormat, Map<String, Object> importParameters, String receiver) {
        notificationService.emitCaseImportStart(caseUuid, variantId, reportUuid, caseFormat, importParameters, receiver);
    }

    void exportNetworkAsynchronously(UUID networkUuid, String variantId, ExportInfos exportInfos) {
        notificationService.emitNetworkExportStart(networkUuid, variantId, exportInfos);
    }

    void exportCaseAsynchronously(UUID caseUuid, String fileName, String format, CompressionType compression, String userId, UUID exportUuid, Map<String, Object> formatParameters) {
        notificationService.emitCaseExportStart(caseUuid, fileName, format, compression, userId, exportUuid, formatParameters);
    }

    private Importer findImporter(String format, UUID caseUuid) {
        Importer importer = Importer.find(importersLoader, format, LocalComputationManager.getDefault(), ImportConfig.CACHE.get());
        if (importer == null) {
            throw NetworkConversionException.createImporterNotFound(format, caseUuid);
        }
        return importer;
    }

    Map<String, Object> getDefaultImportParameters(CaseInfos caseInfos) {
        Importer importer = findImporter(caseInfos.getFormat(), caseInfos.getUuid());
        Map<String, Object> defaultValues = new HashMap<>();
        importer.getParameters()
                .stream()
                .forEach(parameter -> defaultValues.put(parameter.getName(), parameter.getDefaultValue()));
        return defaultValues;
    }

    @Bean
    Consumer<Message<UUID>> consumeCaseImportStart1() {
        return consumeCaseImportStart();
    }

    @Bean
    Consumer<Message<UUID>> consumeCaseImportStart2() {
        return consumeCaseImportStart();
    }

    Consumer<Message<UUID>> consumeCaseImportStart() {
        return message -> {
            try {
                UUID caseUuid = message.getPayload();
                String variantId = message.getHeaders().get(NotificationService.HEADER_VARIANT_ID, String.class);
                String reportUuidStr = message.getHeaders().get(NotificationService.HEADER_REPORT_UUID, String.class);
                UUID reportUuid = reportUuidStr != null ? UUID.fromString(reportUuidStr) : null;
                String receiver = message.getHeaders().get(NotificationService.HEADER_RECEIVER, String.class);
                Map<String, Object> rawParameters = (Map<String, Object>) message.getHeaders().get(NotificationService.HEADER_IMPORT_PARAMETERS);
                Map<String, Object> allImportParameters = new HashMap<>();
                rawParameters.forEach(allImportParameters::put);
                CaseInfos caseInfos = getCaseInfos(caseUuid);
                getDefaultImportParameters(caseInfos).forEach(allImportParameters::putIfAbsent);

                NetworkInfos networkInfos = importCase(caseUuid, variantId, reportUuid, caseInfos.getFormat(), allImportParameters);
                notificationService.emitCaseImportSucceeded(networkInfos, caseInfos.getName(), caseInfos.getFormat(), receiver, allImportParameters);
            } catch (Exception e) {
                throw NetworkConversionException.createConsumerFailure(PowsyblWsProblemDetail.fromException(e, serverNameProvider.serverName()).toString(), e);
            }
        };
    }

    @Bean
    Consumer<Message<UUID>> consumeNetworkExportStart1() {
        return consumeNetworkExportStart();
    }

    @Bean
    Consumer<Message<UUID>> consumeNetworkExportStart2() {
        return consumeNetworkExportStart();
    }

    Consumer<Message<UUID>> consumeNetworkExportStart() {
        return message -> {
            UUID networkUuid = message.getPayload();
            String variantId = message.getHeaders().get(NotificationService.HEADER_VARIANT_ID, String.class);
            String fileName = message.getHeaders().get(NotificationService.HEADER_FILE_NAME, String.class);
            String format = message.getHeaders().get(NotificationService.HEADER_FORMAT, String.class);
            CompressionType compression = CompressionType.valueOf(message.getHeaders().get(NotificationService.HEADER_COMPRESSION, String.class));
            String receiver = message.getHeaders().get(NotificationService.HEADER_RECEIVER, String.class);
            String exportUuidStr = message.getHeaders().get(NotificationService.HEADER_EXPORT_UUID, String.class);
            String exportInfos = message.getHeaders().get(NotificationService.HEADER_EXPORT_INFOS, String.class);
            String exportContentType = "application/zip";
            UUID exportUuid = exportUuidStr != null ? UUID.fromString(exportUuidStr) : null;
            Map<String, Object> formatParameters = extractFormatParameters(message);
            ExportNetworkInfos exportNetworkInfos = null;
            try {
                LOGGER.debug("Processing export for network {} with format {}...", networkUuid, format);
                exportNetworkInfos = networkConversionObserver.observeExportProcessing(
                        format,
                        () -> exportNetwork(networkUuid, variantId, fileName, format, compression, formatParameters)
                );
                String s3Key = exportRootPath + DELIMITER + exportUuid + DELIMITER + exportNetworkInfos.getTempFilePath().getFileName();
                uploadFile(exportNetworkInfos.getTempFilePath(), s3Key);
                notificationService.emitNetworkExportFinished(exportUuid, receiver, exportInfos, s3Key, exportContentType);
            } catch (Exception e) {
                throw NetworkConversionException.createConsumerFailure(PowsyblWsProblemDetail.fromException(e, serverNameProvider.serverName()).toString(), e);
            } finally {
                if (exportNetworkInfos != null) {
                    Path tempDir = exportNetworkInfos.getTempFilePath().getParent();
                    cleanUpTempDir(tempDir);
                }
            }
        };
    }

    public void setFileSystem(FileSystem fileSystem) {
        this.fileSystem = Objects.requireNonNull(fileSystem);
    }

    public void uploadFile(Path filePath, String s3Key) throws IOException {
        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                    .bucket(bucketName)
                    .key(s3Key)
                    .build();
            s3Client.putObject(putRequest, RequestBody.fromFile(filePath));
        } catch (SdkException e) {
            throw new IOException("Error occurred while uploading file to S3: " + e.getMessage());
        }
    }

    public ResponseEntity<InputStreamResource> downloadExportFile(String exportUuid) {
        try {
            ListObjectsV2Request requestBuild = ListObjectsV2Request.builder()
                    .bucket(bucketName)
                    .prefix(exportRootPath + DELIMITER + exportUuid + DELIMITER)
                    .build();
            ListObjectsV2Response response = s3Client.listObjectsV2(requestBuild);
            // We need here to filter directory objects to retrieve the file because some s3 implementations
            // will return in the listing file objets AND directory objects.
            S3Object s3Object = response.contents().stream()
                    .filter(obj -> !obj.key().endsWith(DELIMITER))
                    .findFirst().orElseThrow(() -> createFailedDownloadExportFile(exportUuid));
            GetObjectRequest getRequest = GetObjectRequest.builder()
                    .bucket(bucketName)
                    .key(s3Object.key())
                    .build();
            ResponseInputStream<GetObjectResponse> s3InputStream = s3Client.getObject(getRequest);
            String fileKey = s3Object.key();
            String fileName = s3Object.key().substring(fileKey.lastIndexOf('/') + 1);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentDisposition(ContentDisposition.builder("attachment")
                    .filename(fileName)
                    .build());
            headers.setContentLength(s3InputStream.response().contentLength());
            return ResponseEntity.ok()
                    .headers(headers)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(new InputStreamResource(s3InputStream));
        } catch (NoSuchKeyException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @Bean
    Consumer<Message<UUID>> consumeCaseExportStart1() {
        return consumeCaseExportStart();
    }

    @Bean
    Consumer<Message<UUID>> consumeCaseExportStart2() {
        return consumeCaseExportStart();
    }

    Consumer<Message<UUID>> consumeCaseExportStart() {
        return message -> {
            UUID caseUuid = message.getPayload();
            String format = message.getHeaders().get(NotificationService.HEADER_FORMAT, String.class);
            CompressionType compression = CompressionType.valueOf(message.getHeaders().get(NotificationService.HEADER_COMPRESSION, String.class));
            String fileName = message.getHeaders().get(NotificationService.HEADER_FILE_NAME, String.class);
            String userId = message.getHeaders().get(NotificationService.HEADER_USER_ID, String.class);
            String exportUuidStr = message.getHeaders().get(NotificationService.HEADER_EXPORT_UUID, String.class);
            UUID exportUuid = exportUuidStr != null ? UUID.fromString(exportUuidStr) : null;
            Map<String, Object> formatParameters = extractFormatParameters(message);
            ExportNetworkInfos exportNetworkInfos = null;
            try {
                LOGGER.debug("Processing export for case {} with format {} and compression {} ...", caseUuid, format, compression.name());
                exportNetworkInfos = networkConversionObserver.observeExportProcessing(
                        format,
                        () -> exportCase(caseUuid, format, compression, fileName, formatParameters)
                );
                String s3Key = exportRootPath + DELIMITER + exportUuid + DELIMITER + exportNetworkInfos.getTempFilePath().getFileName();
                uploadFile(exportNetworkInfos.getTempFilePath(), s3Key);
                notificationService.emitCaseExportFinished(exportUuid, userId);
            } catch (Exception e) {
                throw NetworkConversionException.createConsumerFailure(PowsyblWsProblemDetail.fromException(e, serverNameProvider.serverName()).toString(), e);
            } finally {
                if (exportNetworkInfos != null) {
                    Path tempDir = exportNetworkInfos.getTempFilePath().getParent();
                    cleanUpTempDir(tempDir);
                }
            }
        };
    }

    private Map<String, Object> extractFormatParameters(Message<UUID> message) {
        // String longer than 1024 bytes are converted to com.rabbitmq.client.LongString (https://docs.spring.io/spring-amqp/docs/3.0.0/reference/html/#message-properties-converters)
        Map<String, Object> rawParameters = (Map<String, Object>) message.getHeaders().get(NotificationService.HEADER_EXPORT_PARAMETERS);
        Map<String, Object> formatParameters = new HashMap<>();
        if (rawParameters != null) {
            rawParameters.forEach((key, value) -> {
                if (value != null) {
                    formatParameters.put(key, value.toString());
                }
            });
        }
        return formatParameters;
    }

    private NetworkInfos importCaseExec(UUID caseUuid, String variantId, UUID reportUuid, String caseFormat, Map<String, Object> importParameters) {
        CaseDataSourceClient dataSource = new CaseDataSourceClient(caseServerRest, caseUuid);
        ReportNode rootReport = ReportNode.NO_OP;
        ReportNode reporter = ReportNode.NO_OP;
        if (reportUuid != null) {
            String reporterId = "Root";
            rootReport = ReportNode.newRootReportNode()
                    .withAllResourceBundlesFromClasspath()
                    .withMessageTemplate("network.conversion.server.reporterId")
                    .withUntypedValue("reporterId", reporterId)
                    .build();

            String subReporterId = "Import Case : " + dataSource.getBaseName();
            reporter = rootReport.newReportNode()
                    .withMessageTemplate("network.conversion.server.subReporterId")
                    .withUntypedValue("subReporterId", subReporterId)
                    .add();
        }

        AtomicReference<Long> startTime = new AtomicReference<>(System.nanoTime());
        ReportNode finalReporter = reporter;
        Network network = networkConversionObserver.observeImportProcessing(caseFormat, () ->
                importNetwork(caseUuid, caseFormat, dataSource, importParameters, finalReporter));
        UUID networkUuid = networkStoreService.getNetworkUuid(network);
        LOGGER.trace("Import network '{}' : {} seconds", networkUuid, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startTime.get()));
        saveNetwork(network, networkUuid, variantId, rootReport, reportUuid);
        return new NetworkInfos(networkUuid, network.getId());
    }

    private Network importNetwork(UUID caseUuid, String caseFormat, CaseDataSourceClient dataSource, Map<String, Object> importParameters, ReportNode finalReporter) {
        Importer importer = findImporter(caseFormat, caseUuid);
        Properties importProperties = new Properties();
        importParameters.forEach((k, v) -> {
            if (v != null) {
                // String longer than 1024 bytes are converted to com.rabbitmq.client.LongString (https://docs.spring.io/spring-amqp/docs/3.0.0/reference/html/#message-properties-converters)
                importProperties.put(k, (v instanceof LongString) ? v.toString() : v);
            }
        });
        return importer.importData(dataSource, networkStoreService.getNetworkFactory(), importProperties, finalReporter);
    }

    public NetworkInfos importCase(UUID caseUuid, String variantId, UUID reportUuid, String caseFormat, Map<String, Object> importParameters) {
        try {
            return networkConversionObserver.observeImportTotal(caseFormat, () ->
                    importExportExecutionService.supplyAsync(() ->
                            importCaseExec(caseUuid, variantId, reportUuid, caseFormat, importParameters)
                    ).join()
            );
        } catch (CompletionException e) {
            throw NetworkConversionException.createFailedCaseImport(e.getCause());
        }
    }

    private void saveNetwork(Network network, UUID networkUuid, String variantId, ReportNode reporter, UUID reportUuid) {
        CompletableFuture<Void> saveInParallel;
        if (reportUuid == null) {
            saveInParallel = CompletableFuture.allOf(
                networkConversionExecutionService.runAsync(() -> storeNetworkInitialVariants(network, networkUuid, variantId)),
                networkConversionExecutionService.runAsync(() -> insertEquipmentIndexes(network, networkUuid, VariantManagerConstants.INITIAL_VARIANT_ID))
            );
        } else {
            saveInParallel = CompletableFuture.allOf(
                networkConversionExecutionService.runAsync(() -> storeNetworkInitialVariants(network, networkUuid, variantId)),
                networkConversionExecutionService.runAsync(() -> sendReport(networkUuid, reporter, reportUuid)),
                networkConversionExecutionService.runAsync(() -> insertEquipmentIndexes(network, networkUuid, VariantManagerConstants.INITIAL_VARIANT_ID))
            );
        }
        try {
            saveInParallel.get();
        } catch (InterruptedException | ExecutionException e) {
            undoSaveNetwork(networkUuid, reportUuid);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw NetworkConversionException.createFailedNetworkSaving(networkUuid, e);
        }
    }

    private void undoSaveNetwork(UUID networkUuid, UUID reportUuid) {
        CompletableFuture<Void> deleteInParallel;
        if (reportUuid == null) {
            deleteInParallel = CompletableFuture.allOf(
                networkConversionExecutionService.runAsync(() -> networkStoreService.deleteNetwork(networkUuid)),
                networkConversionExecutionService.runAsync(() -> equipmentInfosService.deleteAllOnInitialVariant(networkUuid))
            );
        } else {
            deleteInParallel = CompletableFuture.allOf(
                networkConversionExecutionService.runAsync(() -> networkStoreService.deleteNetwork(networkUuid)),
                networkConversionExecutionService.runAsync(() -> deleteReport(reportUuid)),
                networkConversionExecutionService.runAsync(() -> equipmentInfosService.deleteAllOnInitialVariant(networkUuid))
            );
        }
        try {
            deleteInParallel.get();
        } catch (InterruptedException | ExecutionException e) {
            LOGGER.error(e.getMessage(), e);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean doesNetworkExist(UUID networkUuid) {
        try {
            networkStoreService.getNetwork(networkUuid);
            return true;
        } catch (PowsyblException e) {
            return false;
        }

    }

    private Network getNetwork(UUID networkUuid) {
        try {
            return networkStoreService.getNetwork(networkUuid, PreloadingStrategy.ALL_COLLECTIONS_NEEDED_FOR_BUS_VIEW);
        } catch (PowsyblException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Network '" + networkUuid + "' not found");
        }
    }

    private ExportNetworkInfos exportNetworkExec(UUID networkUuid, String variantId, String fileName,
        String format, CompressionType compression, Map<String, Object> formatParameters) {
        Properties exportProperties = initializePropertiesAndCheckFormat(format, formatParameters);
        Network network = getNetwork(networkUuid);
        if (variantId != null) {
            if (network.getVariantManager().getVariantIds().contains(variantId)) {
                network.getVariantManager().setWorkingVariant(variantId);
            } else {
                throw NetworkConversionException.createVariantIdUnknown(variantId);
            }
        }
        String fileOrNetworkName = fileName != null ? fileName : getNetworkName(network, variantId);
        long networkSize = network.getBusView().getBusStream().count();
        return getExportNetworkInfos(network, format, compression, fileOrNetworkName, exportProperties, networkSize);
    }

    public ExportNetworkInfos exportNetwork(UUID networkUuid, String variantId, String fileName,
        String format, CompressionType compression, Map<String, Object> formatParameters) {
        try {
            return networkConversionObserver.observeExportTotal(format, () ->
                    importExportExecutionService.supplyAsync(() ->
                        networkConversionObserver.observeExportProcessing(
                            format,
                            () -> exportNetworkExec(networkUuid, variantId, fileName, format, compression, formatParameters)))
                        .join()
            );
        } catch (CompletionException e) {
            if (e.getCause() instanceof NetworkConversionException exception) {
                throw exception;
            }
            throw NetworkConversionException.createFailedCaseExport(e);
        }
    }

    public ExportNetworkInfos exportCase(UUID caseUuid, String format, CompressionType compression, String fileName, Map<String, Object> formatParameters) {
        try {
            return networkConversionObserver.observeExportTotal(format, () ->
                importExportExecutionService.supplyAsync(() ->
                    networkConversionObserver.observeExportProcessing(format, () -> exportCaseExec(caseUuid, format, compression, fileName, formatParameters)))
                    .join());
        } catch (CompletionException e) {
            if (e.getCause() instanceof NetworkConversionException exception) {
                throw exception;
            }
            throw NetworkConversionException.createFailedCaseExport(e);
        }
    }

    public ExportNetworkInfos exportCaseExec(UUID caseUuid, String format, CompressionType compression, String fileName, Map<String, Object> formatParameters) {
        Properties exportProperties = initializePropertiesAndCheckFormat(format, formatParameters);
        CaseDataSourceClient dataSource = new CaseDataSourceClient(caseServerRest, caseUuid);

        // build import properties to import all available extensions
        // TODO : Check at next powsybl upgrade if this code is still required. To be removed if not useful anymore
        Properties importProperties = new Properties();
        ImportExportFormatMeta caseImportParameters = getCaseImportParameters(caseUuid);
        Optional<ParamMeta> paramExtensions = caseImportParameters.getParameters().stream().filter(param -> param.getName().endsWith("extensions") && param.getType() == STRING_LIST).findFirst();
        paramExtensions.ifPresent(paramMeta -> importProperties.put(paramMeta.getName(), paramMeta.getPossibleValues()));

        Network network = Network.read(dataSource, LocalComputationManager.getDefault(), ImportConfig.load(),
                importProperties, NetworkFactory.find("NetworkStore"), new ImportersServiceLoader(), ReportNode.NO_OP);
        String fileOrNetworkName = fileName != null ? fileName : DataSourceUtil.getBaseName(dataSource.getBaseName());
        long networkSize = network.getBusView().getBusStream().count();
        return getExportNetworkInfos(network, format, compression, fileOrNetworkName, exportProperties, networkSize);
    }

    private String getNetworkName(Network network, String variantId) {
        String networkName = network.getNameOrId();
        networkName += "_" + (variantId == null ? VariantManagerConstants.INITIAL_VARIANT_ID : variantId);
        return networkName;
    }

    Map<String, ImportExportFormatMeta> getAvailableFormat() {
        Collection<String> formatsIds = Exporter.getFormats();
        Map<String, ImportExportFormatMeta> ret = formatsIds.stream().map(formatId -> {
            Exporter exporter = Exporter.find(formatId);
            List<ParamMeta> paramsMeta = exporter.getParameters()
                    .stream()
                    .filter(pp -> pp.getScope().equals(ParameterScope.FUNCTIONAL))
                    .map(pp -> new ParamMeta(pp.getName(), pp.getType(), pp.getDescription(), pp.getDefaultValue(), pp.getPossibleValues()))
                    .collect(Collectors.toList());
            return Pair.of(formatId, new ImportExportFormatMeta(formatId, paramsMeta));
        }).collect(Collectors.toMap(Pair::getLeft, Pair::getRight));
        return ret;
    }

    ImportExportFormatMeta getCaseImportParameters(UUID caseUuid) {
        CaseInfos caseInfos = getCaseInfos(caseUuid);
        Importer importer = findImporter(caseInfos.getFormat(), caseUuid);
        List<ParamMeta> paramsMeta = importer.getParameters()
                .stream()
                .filter(pp -> pp.getScope().equals(ParameterScope.FUNCTIONAL))
                .map(pp -> new ParamMeta(pp.getName(), pp.getType(), pp.getDescription(), pp.getDefaultValue(), pp.getPossibleValues()))
                .collect(Collectors.toList());
        return new ImportExportFormatMeta(caseInfos.getFormat(), paramsMeta);
    }

    CaseInfos getCaseInfos(UUID caseUuid) {
        return caseServerRest.get().uri("/v1/cases/" + caseUuid + "/infos")
            .retrieve()
            .body(CaseInfos.class);
    }

    void setCaseServerRest(RestClient caseServerRest) {
        this.caseServerRest = Objects.requireNonNull(caseServerRest, "caseServerRest can't be null");
    }

    NetworkInfos importCgmesCase(UUID caseUuid, List<BoundaryInfos> boundaries) {
        String caseFormat = "CGMES";
        if (CollectionUtils.isEmpty(boundaries)) {  // no boundaries given, standard import
            return importCase(caseUuid, null, UUID.randomUUID(), caseFormat, new HashMap<>());
        } else {  // import using the given boundaries
            CaseDataSourceClient dataSource = new CgmesCaseDataSourceClient(caseServerRest, caseUuid, boundaries);
            Map<String, Object> importParameters = Collections.emptyMap();
            Network network = networkConversionObserver.observeImportTotal(caseFormat, () -> {
                Network n = importNetwork(caseUuid, caseFormat, dataSource, importParameters, ReportNode.NO_OP);
                networkStoreService.flush(n);
                return n;
            });
            UUID networkUuid = networkStoreService.getNetworkUuid(network);
            return new NetworkInfos(networkUuid, network.getId());
        }
    }

    private void storeNetworkInitialVariants(Network network, UUID networkUuid, String variantId) {
        AtomicReference<Long> startTime = new AtomicReference<>(System.nanoTime());
        try {
            networkStoreService.flush(network);
            if (variantId != null) {
                // cloning network initial variant into variantId
                networkStoreService.cloneVariant(networkUuid, VariantManagerConstants.INITIAL_VARIANT_ID, variantId);
            }
        } finally {
            LOGGER.trace("Flush network '{}' in parallel : {} seconds", networkUuid, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startTime.get()));
        }
    }

    private void insertEquipmentIndexes(Network network, UUID networkUuid, String variantId) {
        AtomicReference<Long> startTime = new AtomicReference<>(System.nanoTime());
        try {
            equipmentInfosService.addAll(new ArrayList<>(getEquipmentInfos(network, networkUuid, variantId).values()));
        } finally {
            LOGGER.trace("Indexation network '{}' in parallel : {} seconds", networkUuid, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startTime.get()));
        }
    }

    private Map<String, EquipmentInfos> getEquipmentInfos(Network network, UUID networkUuid, String variantId) {
        return TYPES_FOR_INDEXING.stream()
                .flatMap(network::getIdentifiableStream)
                .collect(Collectors.toMap(Identifiable::getId, equipment -> toEquipmentInfos(equipment, networkUuid, variantId)));
    }

    private void sendReport(UUID networkUuid, ReportNode reportNode, UUID reportUuid) {
        AtomicReference<Long> startTime = new AtomicReference<>(System.nanoTime());
        var resourceUrl = DELIMITER + REPORT_API_VERSION + DELIMITER + "reports" + DELIMITER + reportUuid.toString();
        try {
            reportServerRest.put()
                    .uri(resourceUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(reportNode))
                    .retrieve()
                    .toEntity(ReportNode.class);
        } catch (JsonProcessingException error) {
            throw new PowsyblException("error creating report", error);
        } finally {
            LOGGER.trace("Save reports for network '{}' in parallel : {} seconds", networkUuid, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startTime.get()));
        }
    }

    private void deleteReport(UUID reportUuid) {
        var resourceUrl = DELIMITER + REPORT_API_VERSION + DELIMITER + "reports" + DELIMITER + reportUuid.toString();
        reportServerRest.delete()
                .uri(resourceUrl)
                .retrieve()
                .toBodilessEntity();
    }

    public void setReportServerRest(RestClient reportServerRest) {
        this.reportServerRest = Objects.requireNonNull(reportServerRest, "reportServerRest can't be null");
    }

    public void reindexAllEquipments(UUID networkUuid) {
        AtomicReference<Long> startTime = new AtomicReference<>(System.nanoTime());
        try {
            Network initialNetwork = getNetwork(networkUuid);

            // delete all network equipments infos. deleting a lot of documents in ElasticSearch is slow, we delete the index instead in maintenance script before reindexing
            deleteAllEquipmentInfosByNetworkUuid(networkUuid);

            // save initial variant infos
            Map<String, EquipmentInfos> initialVariantEquipmentInfos = getEquipmentInfos(initialNetwork, networkUuid, VariantManagerConstants.INITIAL_VARIANT_ID);
            equipmentInfosService.addAll(new ArrayList<>(initialVariantEquipmentInfos.values()));

            // get variant ids without the initial that is already processed and is the reference
            List<String> variantIds = initialNetwork.getVariantManager()
                    .getVariantIds()
                    .stream()
                    .filter(variantId -> !variantId.equals(VariantManagerConstants.INITIAL_VARIANT_ID))
                    .toList();

            for (String variantId : variantIds) {
                // switch to working variant and change initial variant infos variantId for comparisons
                // get a new network (and associated cache) to avoid loading all variants in the same cache
                Network currentNetwork = getNetwork(networkUuid);
                currentNetwork.getVariantManager().setWorkingVariant(variantId);
                initialVariantEquipmentInfos.values().forEach(equipmentInfos ->
                        equipmentInfos.setVariantId(variantId));

                // get current variant infos
                Map<String, EquipmentInfos> currentVariantEquipmentInfos = getEquipmentInfos(currentNetwork, networkUuid, variantId);

                List<EquipmentInfos> createdEquipmentInfos = currentVariantEquipmentInfos.entrySet().stream()
                        .filter(entry -> !initialVariantEquipmentInfos.containsKey(entry.getKey()))
                        .map(Map.Entry::getValue)
                        .toList();

                // check if there are changes between current and initial variants infos
                List<EquipmentInfos> modifiedEquipmentInfos = currentVariantEquipmentInfos.entrySet().stream()
                        .filter(entry -> {
                            EquipmentInfos initialEquipmentInfo = initialVariantEquipmentInfos.get(entry.getKey());
                            return initialEquipmentInfo != null && !Objects.equals(initialEquipmentInfo, entry.getValue());
                        })
                        .map(Map.Entry::getValue)
                        .toList();

                List<TombstonedEquipmentInfos> tombstonedEquipmentInfos = initialVariantEquipmentInfos.keySet().stream()
                        .filter(equipmentInfos -> !currentVariantEquipmentInfos.containsKey(equipmentInfos))
                        .map(equipmentInfos -> TombstonedEquipmentInfos.builder()
                                .networkUuid(networkUuid)
                                .variantId(variantId)
                                .id(equipmentInfos)
                                .build())
                        .collect(Collectors.toList());

                // save all to ElasticSearch
                equipmentInfosService.addAll(createdEquipmentInfos);
                equipmentInfosService.addAll(modifiedEquipmentInfos);
                equipmentInfosService.addAllTombstonedEquipmentInfos(tombstonedEquipmentInfos);
            }
        } catch (Exception e) {
            throw createFailedNetworkReindex(networkUuid, e);
        } finally {
            LOGGER.trace("Indexation network '{}' in parallel : {} seconds", networkUuid, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startTime.get()));
        }
    }

    public void deleteAllEquipmentInfosByNetworkUuid(UUID networkUuid) {
        equipmentInfosService.deleteAllByNetworkUuid(networkUuid);
    }

    public List<EquipmentInfos> getAllEquipmentInfos(UUID networkUuid) {
        return equipmentInfosService.findAll(networkUuid);
    }

    public List<EquipmentInfos> getAllEquipmentInfosByNetworkUuidAndVariantId(UUID networkUuid, String variantId) {
        return equipmentInfosService.findAllByNetworkUuidAndVariantId(networkUuid, variantId);
    }

    public List<TombstonedEquipmentInfos> getAllTombstonedEquipmentInfosByNetworkUuidAndVariantId(UUID networkUuid, String variantId) {
        return equipmentInfosService.findAllTombstonedByNetworkUuidAndVariantId(networkUuid, variantId);
    }

    public boolean hasEquipmentInfos(UUID networkUuid) {
        return equipmentInfosService.count(networkUuid) > 0;
    }

    private Properties initializePropertiesAndCheckFormat(String format, Map<String, Object> formatParameters) {
        if (!Exporter.getFormats().contains(format)) {
            throw NetworkConversionException.createUnsupportedFormat(format);
        }
        Properties exportProperties = null;
        if (formatParameters != null) {
            exportProperties = new Properties();
            exportProperties.putAll(formatParameters);
        }
        return exportProperties;
    }

    ExportNetworkInfos getExportNetworkInfos(Network network, String format, CompressionType compression,
                                              String fileOrNetworkName, Properties exportProperties,
                                              long networkSize) {
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory(fileSystem.getPath(TMP_DIR), "export_", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            String finalFileOrNetworkName = fileOrNetworkName.replace('/', '_');
            DirectoryDataSource dataSource = new DirectoryDataSource(tempDir, finalFileOrNetworkName);
            network.write(format, exportProperties, dataSource);

            Set<String> fileNames = dataSource.listNames(".*");
            if (fileNames.isEmpty()) {
                throw new IOException("No files were created during export");
            }

            Optional<String> mainFileNameWithExtension = getMainFileNameWithExtension(finalFileOrNetworkName, fileNames);
            Path filePath = null;
            if (compression == CompressionType.ZIP) {
                // We assume that if no main file was produced, then it's a format where the data extension doesn't have to be repeated in the name of the zip file
                filePath = createZipFile(tempDir, mainFileNameWithExtension.orElse(finalFileOrNetworkName), fileNames);
            } else if (compression == CompressionType.GZIP) {
                String fileName;
                if (fileNames.size() == 1) {
                    // Only one file, we take it as is, it doesn't have to be the main file.
                    fileName = fileNames.iterator().next();
                } else {
                    // In this case we ignore other files, user asked for gz which can only have one file. In the future we may want to error or switch to zip instead.
                    fileName = mainFileNameWithExtension.orElseThrow(() -> createNoAppropriateFileNameException(compression, fileNames));
                }
                filePath = createGzipFile(tempDir, fileName);
            }
            return filePath != null ? new ExportNetworkInfos(filePath.getFileName().toString(), filePath, networkSize) : null;
        } catch (Exception e) {
            if (tempDir != null) {
                cleanUpTempDir(tempDir);
            }
            throw NetworkConversionException.failedToStreamNetworkToFile(e);
        }
    }

    /*
    We have several cases here:
    - The exporter exports a simple file with the extension, so we retrieve the entire name with the extension
    - The exporter exports the main file with companion files (with anonymized data for example),
    the only file that should match is the main file with the extension
    - The case of CGMES where several files are exported that does not match, so we return Optional.empty(),
    and it should fall back for CGMES case where it is the expected bahavior.

    This is sensitive because it relies on exporters implementation since APIs are not complete enough to be sure
    we retrieve the main file if there is one
     */
    static Optional<String> getMainFileNameWithExtension(String finalFileOrNetworkName, Set<String> fileNames) {
        String fileNamePrefix = finalFileOrNetworkName + ".";
        return fileNames.stream()
                .filter(fileName -> fileName.startsWith(fileNamePrefix) && fileName.length() > fileNamePrefix.length())
                .findFirst();
    }

    static IllegalStateException createNoAppropriateFileNameException(CompressionType compressionType, Set<String> fileNames) {
        return new IllegalStateException(
                "Impossible to create a %s because the exporter didn't create an appropriate file name: %s"
                        .formatted(compressionType, String.join(", ", fileNames)));
    }

    private Path createZipFile(Path tempDir, String fileOrNetworkName, Set<String> fileNames) throws IOException {
        Path zipFile = tempDir.resolve(fileOrNetworkName + ".zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipFile))) {
            for (String fileName : fileNames) {
                Path sourceFile = tempDir.resolve(fileName);
                zos.putNextEntry(new ZipEntry(fileName));
                try (InputStream is = Files.newInputStream(sourceFile)) {
                    is.transferTo(zos);
                }
                zos.closeEntry();
            }
        }
        return zipFile;
    }

    private Path createGzipFile(Path tempDir, String fileName) throws IOException {
        Path gzipFile = tempDir.resolve(fileName + ".gz");
        try (
            InputStream is = Files.newInputStream(tempDir.resolve(fileName));
            GZIPOutputStream gos = new GZIPOutputStream(Files.newOutputStream(gzipFile))
        ) {
            is.transferTo(gos);
        }

        return gzipFile;
    }

    private void cleanUpTempDir(Path tempDirPath) {
        try {
            if (Files.exists(tempDirPath)) {
                FileSystemUtils.deleteRecursively(tempDirPath);
            }
        } catch (IOException e) {
            LOGGER.error(e.getMessage(), e);
        }
    }
}
