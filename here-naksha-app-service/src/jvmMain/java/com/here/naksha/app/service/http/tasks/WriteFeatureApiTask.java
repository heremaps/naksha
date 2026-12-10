/*
 * Copyright (C) 2017-2024 HERE Europe B.V.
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
package com.here.naksha.app.service.http.tasks;

import static com.here.naksha.app.service.http.apis.ApiParams.extractParamAsStringList;
import static com.here.naksha.app.service.http.apis.ApiParams.queryParamsFromRequest;
import static com.here.naksha.app.service.http.apis.ApiParams.validateFeatureId;
import static com.here.naksha.app.service.http.tasks.processor.Mom10PostProcessor.MOM_10_POST_PROCESSOR;
import static com.here.naksha.app.service.http.tasks.processor.Mom10PreProcessor.MOM_10_PRE_PROCESSOR;
import static com.here.naksha.app.service.http.tasks.processor.SequentialPreProcessor.combine;
import static com.here.naksha.common.http.apis.ApiParamsConst.ADD_TAGS;
import static com.here.naksha.common.http.apis.ApiParamsConst.FEATURE_ID;
import static com.here.naksha.common.http.apis.ApiParamsConst.FEATURE_IDS;
import static com.here.naksha.common.http.apis.ApiParamsConst.REMOVE_TAGS;
import static com.here.naksha.common.http.apis.ApiParamsConst.SPACE_ID;
import static com.here.naksha.lib.core.models.storage.ReadFeaturesProxyWrapper.proxyWrapperOf;
import static naksha.model.util.RequestHelper.atomicUpdateFeatureRequest;
import static naksha.model.util.RequestHelper.nonAtomicUpdateFeatureRequest;

import com.here.naksha.app.service.http.HttpResponseType;
import com.here.naksha.app.service.http.NakshaHttpVerticle;
import com.here.naksha.app.service.http.apis.ApiParams;
import com.here.naksha.app.service.http.tasks.processor.FeaturePreProcessor;
import com.here.naksha.app.service.http.tasks.processor.TagsPreProcessor;
import com.here.naksha.app.service.models.FeatureCollectionRequest;
import com.here.naksha.lib.core.INaksha;
import com.here.naksha.lib.core.models.payload.XyzResponse;
import com.here.naksha.lib.core.models.payload.events.QueryParameterList;
import com.here.naksha.lib.core.models.storage.ReadFeaturesProxyWrapper;
import com.here.naksha.lib.view.ViewSuccessResult;
import io.vertx.ext.web.RoutingContext;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import naksha.base.MapProxy;
import naksha.diff.Difference;
import naksha.diff.DifferenceCalculator;
import naksha.diff.DifferenceFilter;
import naksha.diff.Patcher;
import naksha.model.NakshaContext;
import naksha.base.NakshaError;
import naksha.base.NakshaException;
import naksha.model.SessionOptions;
import naksha.model.objects.NakshaFeature;
import naksha.model.objects.NakshaFeatureList;
import naksha.model.request.ErrorResponse;
import naksha.model.request.ReadFeatures;
import naksha.model.request.Response;
import naksha.model.request.SuccessResponse;
import naksha.model.request.Write;
import naksha.model.request.WriteRequest;
import naksha.model.util.RequestHelper;
import naksha.model.util.ResultHelper;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class WriteFeatureApiTask extends AbstractApiTask<XyzResponse> {

  private static final Logger logger = LoggerFactory.getLogger(WriteFeatureApiTask.class);
  private final @NotNull WriteFeatureApiReqType reqType;

  public enum WriteFeatureApiReqType {
    CREATE_FEATURES,
    UPSERT_FEATURES,
    UPDATE_BY_ID,
    DELETE_FEATURES,
    DELETE_BY_ID,
    PATCH_BY_ID
  }

  public WriteFeatureApiTask(
      final @NotNull WriteFeatureApiReqType reqType,
      final @NotNull NakshaHttpVerticle verticle,
      final @NotNull INaksha nakshaHub,
      final @NotNull RoutingContext routingContext,
      final @NotNull NakshaContext nakshaContext
  ) {
    super(verticle, nakshaHub, routingContext, nakshaContext);
    this.reqType = reqType;
  }

  /**
   * Initializes this task.
   */
  @Override
  protected void init() {
  }

  /**
   * Execute this task.
   *
   * @return the response.
   */
  @Override
  protected @NotNull XyzResponse execute() {
    logger.info("Received Http request {}", this.reqType);
    // Custom execute logic to process input API request based on reqType
    try {
      return switch (this.reqType) {
        case CREATE_FEATURES -> executeCreateOrPatchFeatures();
        case UPSERT_FEATURES -> executeUpsertFeatures();
        case UPDATE_BY_ID -> executeUpdateFeature();
        case DELETE_FEATURES -> executeDeleteFeatures();
        case DELETE_BY_ID -> executeDeleteFeature();
        case PATCH_BY_ID -> executePatchFeatureById();
        default -> executeUnsupported();
      };
    } catch (NakshaException ex) {
      logger.warn("Known exception while processing request. ", ex);
      return verticle.sendErrorResponse(routingContext, ex.getError());
    } catch (Exception ex) {
      logger.error("Unexpected error while processing request. ", ex);
      return verticle.sendErrorResponse(
          routingContext, NakshaError.EXCEPTION, "Internal error : " + ex.getMessage());
    }
  }

  private @NotNull XyzResponse executeCreateOrPatchFeatures() {
    // Deserialize input request
    final FeatureCollectionRequest collectionRequest = parseRequestBodyAs(FeatureCollectionRequest.class);
    final NakshaFeatureList features = collectionRequest.getFeatures();
    if (features.isEmpty()) {
      return verticle.sendErrorResponse(routingContext, NakshaError.ILLEGAL_ARGUMENT, "Can't create empty features");
    }

    // Parse API parameters
    final String spaceId = ApiParams.extractMandatoryPathParam(routingContext, SPACE_ID);
    final QueryParameterList queryParams = queryParamsFromRequest(routingContext);
    final List<String> addTags = extractParamAsStringList(queryParams, ADD_TAGS);
    final List<String> removeTags = extractParamAsStringList(queryParams, REMOVE_TAGS);

    return patchAndPreProcess(spaceId, features, HttpResponseType.FEATURE_COLLECTION, preProcessor(removeTags, addTags));
  }

  private @NotNull XyzResponse executeUpsertFeatures() {
    // Deserialize input request
    final FeatureCollectionRequest collectionRequest = parseRequestBodyAs(FeatureCollectionRequest.class);
    final NakshaFeatureList features = collectionRequest.getFeatures();
    if (features.isEmpty()) {
      return verticle.sendErrorResponse(routingContext, NakshaError.ILLEGAL_ARGUMENT, "Can't update empty features");
    }

    // Parse API parameters
    final String spaceId = ApiParams.extractMandatoryPathParam(routingContext, SPACE_ID);
    final QueryParameterList queryParams = queryParamsFromRequest(routingContext);
    final List<String> addTags = extractParamAsStringList(queryParams, ADD_TAGS);
    final List<String> removeTags = extractParamAsStringList(queryParams, REMOVE_TAGS);

    // as applicable, modify features based on parameters supplied
    final FeaturePreProcessor<NakshaFeature> preProcessor = preProcessor(removeTags, addTags);
    final WriteRequest wrRequest = new WriteRequest();
    for (final NakshaFeature feature : features) {
      preProcessor.preProcess(feature);
      if (hasSpecifiedVersion(feature)) {
        // version defined - perform atomic update including version validation
        wrRequest.add(new Write().updateFeature(null, spaceId, feature, true));
      } else {
        // no version - overwrite the feature, regardless whether it exists or not (forceful upsert)
        wrRequest.add(new Write().upsertFeature(null, spaceId, feature));
      }
    }

    // Forward request to NH Space Storage writer instance
    Response response = executeWriteRequestFromSpaceStorage(wrRequest);
    // transform WriteResult to Http FeatureCollection response
    return transformWriteResultToXyzCollectionResponse(response, false, MOM_10_POST_PROCESSOR);
  }

  private @NotNull XyzResponse executeUpdateFeature() {
    // Deserialize input request
    final NakshaFeature feature = parseRequestBodyAs(NakshaFeature.class);

    // Parse API parameters
    final String spaceId = ApiParams.extractMandatoryPathParam(routingContext, SPACE_ID);
    final QueryParameterList queryParams = queryParamsFromRequest(routingContext);
    final List<String> addTags = extractParamAsStringList(queryParams, ADD_TAGS);
    final List<String> removeTags = extractParamAsStringList(queryParams, REMOVE_TAGS);

    // Validate parameters
    validateFeatureId(routingContext, feature.getId());

    // as applicable, modify features based on parameters supplied
    FeaturePreProcessor<NakshaFeature> preProcessor = preProcessor(removeTags, addTags);
    preProcessor.preProcess(feature);
    WriteRequest writeRequest;
    if (hasSpecifiedVersion(feature)) {
      // version defined - perform atomic update including version validation
      writeRequest = atomicUpdateFeatureRequest(null, spaceId, feature);
    } else {
      // no version - perform non atomic update (force update, without version check)
      writeRequest = nonAtomicUpdateFeatureRequest(null, spaceId, feature);
    }

    // Forward request to NH Space Storage writer instance
    Response response = executeWriteRequestFromSpaceStorage(writeRequest);
    // transform WriteResult to Http FeatureCollection response
    return transformResponseToXyzFeatureResponse(response, NakshaFeature.class, NoElementsStrategy.FAIL_ON_NO_ELEMENTS);
  }

  private boolean hasSpecifiedVersion(NakshaFeature feature) {
    return feature.getProperties().getXyz().getUuid() != null;
  }

  private @NotNull XyzResponse executeDeleteFeatures() {
    // Deserialize input request
    final QueryParameterList queryParameters = queryParamsFromRequest(routingContext);
    final List<String> features = extractParamAsStringList(queryParameters, FEATURE_IDS);
    if (features == null || features.isEmpty()) {
      return verticle.sendErrorResponse(
          routingContext, NakshaError.ILLEGAL_ARGUMENT, "Missing feature id parameter");
    }

    // Parse API parameters
    final String spaceId = ApiParams.extractMandatoryPathParam(routingContext, SPACE_ID);

    final WriteRequest wrRequest = RequestHelper.deleteFeaturesByIdsRequest(null, spaceId, features);

    // Forward request to NH Space Storage writer instance
    Response response = executeWriteRequestFromSpaceStorage(wrRequest);
    // transform WriteResult to Http FeatureCollection response
    return transformWriteResultToXyzCollectionResponse(response, true, MOM_10_POST_PROCESSOR);
  }

  private @NotNull XyzResponse executeDeleteFeature() {
    // Parse API parameters
    final String spaceId = ApiParams.extractMandatoryPathParam(routingContext, SPACE_ID);
    final String featureId = ApiParams.extractMandatoryPathParam(routingContext, FEATURE_ID);

    // prepare request
    final WriteRequest wrRequest = RequestHelper.deleteFeatureByIdRequest(null, spaceId, featureId);

    // Forward request to NH Space Storage writer instance
    Response response = executeWriteRequestFromSpaceStorage(wrRequest);
    // transform WriteResult to Http FeatureCollection response
    return transformResponseToXyzFeatureResponse(response, NakshaFeature.class, NoElementsStrategy.NOT_FOUND_ON_NO_ELEMENTS);
  }

  private static final int MAX_RETRY_ATTEMPT = 5;

  private @NotNull XyzResponse executePatchFeatureById() {

    final NakshaFeature featureFromRequest = parseRequestBodyAs(NakshaFeature.class);

    final String spaceId = ApiParams.extractMandatoryPathParam(routingContext, SPACE_ID);
    final QueryParameterList queryParams = queryParamsFromRequest(routingContext);
    final List<String> addTags = extractParamAsStringList(queryParams, ADD_TAGS);
    final List<String> removeTags = extractParamAsStringList(queryParams, REMOVE_TAGS);

    // Validate parameters
    validateFeatureId(routingContext, featureFromRequest.getId());

    final List<NakshaFeature> featuresFromRequest = new ArrayList<>(1);
    featuresFromRequest.add(featureFromRequest);
    return patchAndPreProcess(spaceId, featuresFromRequest, HttpResponseType.FEATURE, preProcessor(removeTags, addTags));
  }

  private XyzResponse patchAndPreProcess(
      @NotNull String spaceId,
      @NotNull List<NakshaFeature> featuresFromRequest,
      @NotNull HttpResponseType responseType,
      @Nullable FeaturePreProcessor<NakshaFeature> preProcessor) {
    return patchAndPreProcess(spaceId, featuresFromRequest, responseType, preProcessor, 0);
  }

  private XyzResponse patchAndPreProcess(
      @NotNull String spaceId,
      @NotNull List<NakshaFeature> featuresFromRequest,
      @NotNull HttpResponseType responseType,
      @Nullable FeaturePreProcessor<NakshaFeature> preProcessor,
      int retry
  ) {

    // Extract ids so that we can fetch existing features
    final List<String> requestFeaturesIds = new ArrayList<>();
    for (NakshaFeature feature : featuresFromRequest) {
      requestFeaturesIds.add(feature.getId());
    }

    // Fetch features that already exist in the storage
    final ReadFeatures getExistingFeatures = proxyWrapperOf(RequestHelper.readFeaturesByIdsRequest(null, spaceId, requestFeaturesIds))
        .withReadRequestType(ReadFeaturesProxyWrapper.ReadRequestType.GET_BY_IDS)
        .addQueryParameter(FEATURE_IDS, requestFeaturesIds);
    Response existingFeaturesResp = executeReadRequestFromSpaceStorage(getExistingFeatures);

    // Handle response - group existing features by id (optimize subsequent traversals)
    MapProxy<String, NakshaFeature> existingFeaturesById;
    if (existingFeaturesResp instanceof SuccessResponse successResponse) {
      existingFeaturesById = ResultHelper.extractAndGroupAllFeaturesById(successResponse, NakshaFeature.class);
    } else if (existingFeaturesResp instanceof ErrorResponse errorResponse) {
      logger.error("Error encountered while reading features from storage. Feature ids: {}, error: {}", requestFeaturesIds, errorResponse.getError());
      return verticle.sendErrorResponse(routingContext, errorResponse.getError());
    } else {
      logger.error("Unexpected response while reading features from storage. Feature ids: {}, unknown response: {}",
          requestFeaturesIds,
          existingFeaturesResp
      );
      return verticle.sendErrorResponse(routingContext,
          new NakshaError(NakshaError.EXCEPTION, "Unexpected response while reading features from storage: " + existingFeaturesResp));
    }
    if (existingFeaturesById.isEmpty()) {
      if (responseType == HttpResponseType.FEATURE) {
        logger.error(
                "Unexpected null result while reading current versions in storage of targeted features for PATCH. The feature ({}) does not exist.",
                requestFeaturesIds);
        return verticle.sendErrorResponse(routingContext, new NakshaError(NakshaError.NOT_FOUND, "Feature does not exist."));
      } else if (!responseType.equals(HttpResponseType.FEATURE_COLLECTION)) {
        logger.error("Unsupported HttpResponseType was called: {}", responseType);
        return verticle.sendErrorResponse(routingContext, new NakshaError(NakshaError.EXCEPTION, "Internal server error."));
      }
    }

    // Prepare WriteRequest - separating insert from updates and keeping the order of the features from the request
    WriteRequest insertsAndUpdates = new WriteRequest();
    final Set<String> inheritedIds = existingFeaturesResp instanceof ViewSuccessResult viewResult
        ? viewResult.getInheritedFeatureIds() : Set.of();
    final Set<String> createIds = new HashSet<>();
    for (NakshaFeature featureFromRequest : featuresFromRequest) {
      NakshaFeature correspondingExistingFeature = (NakshaFeature) existingFeaturesById.getPath(featureFromRequest.getId());
      if (correspondingExistingFeature == null) {
        // Feature not yet persisted - just insert
        preProcessor.preProcess(featureFromRequest);
        insertsAndUpdates.add(new Write().createFeature(null, spaceId, featureFromRequest));
        createIds.add(featureFromRequest.getId());
      } else {
        final boolean inherited = inheritedIds.contains(featureFromRequest.getId());
        if (inherited) {
          final String requestedUuid = featureFromRequest.getProperties().getXyz().getUuid();
          final String sourceUuid = correspondingExistingFeature.getProperties().getXyz().getUuid();
          if (requestedUuid != null && !requestedUuid.equals(sourceUuid)) {
            return verticle.sendErrorResponse(routingContext,
                new NakshaError(NakshaError.CONFLICT, "The base feature does not match the requested version"));
          }
        }
        NakshaFeature patchedFeature = patchedFeature(featureFromRequest, correspondingExistingFeature);
        preProcessor.preProcess(patchedFeature);
        insertsAndUpdates.add(preparePatchedWrite(spaceId, patchedFeature, inherited));
        if (inherited) createIds.add(featureFromRequest.getId());
      }
    }

    // Forward request to NH Space Storage writer instance
    return naksha().getSpaceStorage().useWriteSession(SessionOptions.from(context(), true), writer -> {
      final Response wrResponse = writer.execute(insertsAndUpdates);
      if (wrResponse == null) {
        // unexpected null response
        writer.rollback();
        writer.close();
        return verticle.sendErrorResponse(routingContext, new NakshaError(NakshaError.EXCEPTION, "Unexpected null result."));
      } else if (wrResponse instanceof ErrorResponse er) {
        writer.rollback();
        writer.close();
        final NakshaError error = er.getError();
        // If the error was due to CONFLICT we assume concurrent modification and retry
        if (shouldRetryPatch(error, createIds)) {
          if (retry >= MAX_RETRY_ATTEMPT) {
            String msg = "Max retry attempt for PATCH REST API reached, too many concurrent modification, error: " + error.getMsg();
            logger.error(msg, error.getCause());
            return verticle.sendErrorResponse(routingContext, new NakshaError(NakshaError.CONFLICT, msg, error.getCause()));
          }
          return patchAndPreProcess(spaceId, featuresFromRequest, responseType, preProcessor, retry + 1);
        } else {
          String msg = "Error encountered while writing the patched features to storage, error: " + error.getMsg();
          logger.error(msg, error.getCause());
          // TODO CASL-1198 Should we get failed features IDs in naskha errors.
          return verticle.sendErrorResponse(routingContext, new NakshaError(error.getCode(), msg, error.getCause()));
        }
      } else {
        if (responseType.equals(HttpResponseType.FEATURE)) {
          return transformResponseToXyzFeatureResponse(wrResponse, NakshaFeature.class, NoElementsStrategy.FAIL_ON_NO_ELEMENTS);
        }
        return transformWriteResultToXyzCollectionResponse(wrResponse, false, MOM_10_POST_PROCESSOR);
      }
    });
  }

  /**
   * A base-only view feature has no writable-layer predecessor: CREATE asserts absence atomically. Ordinary updates retain their UUID/version requirement, including rejection of an unresolved atomic version.
   * @since 3.0
   */
  static Write preparePatchedWrite(String spaceId, NakshaFeature patchedFeature, boolean inherited) {
    if (inherited) return new Write().createFeature(null, spaceId, patchedFeature);
    return new Write().updateFeature(null, spaceId, patchedFeature, true);
  }

  /**
   * Includes the race where another request creates a delta after the PATCH read snapshot. Retrying rereads and merges that delta rather than overwriting it with stale base data.
   * @since 3.0
   */
  static boolean shouldRetryPatch(NakshaError error, Set<String> createIds) {
    return NakshaError.CONFLICT.equals(error.getCode())
        || NakshaError.FEATURE_EXISTS.equals(error.getCode()) && createIds.contains(error.getId());
  }

  static NakshaFeature patchedFeature(
      @NotNull NakshaFeature featureFromRequest,
      @NotNull NakshaFeature featureToPatchFromStorage
  ) {
    // The decoded feature may share mutable contents with a cached tuple. Patch and preprocess a private copy.
    NakshaFeature featureCopy = featureToPatchFromStorage.copy(true);
    Difference difference = DifferenceCalculator.calculateDifference(featureCopy, featureFromRequest);
    DifferenceFilter.removeAllRemoveOpFromMaps(difference);
    return Patcher.patch(featureCopy, difference);
  }

  private FeaturePreProcessor<NakshaFeature> preProcessor(List<String> removeTags, List<String> addTags) {
    return combine(MOM_10_PRE_PROCESSOR, new TagsPreProcessor(removeTags, addTags));
  }
}
