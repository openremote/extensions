/*
 * Copyright 2025, OpenRemote Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.openremote.extension.hawkbit.manager;

import static org.openremote.model.syslog.SyslogCategory.API;
import static org.openremote.model.util.MapAccess.getString;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.jboss.resteasy.client.jaxrs.ResteasyWebTarget;
import org.jboss.resteasy.plugins.providers.jackson.ResteasyJackson2Provider;
import org.jboss.resteasy.plugins.providers.multipart.MultipartFormDataWriter;
import org.openremote.container.timer.TimerService;
import org.openremote.container.web.WebTargetBuilder;
import org.openremote.extension.hawkbit.manager.hawkbit.*;
import org.openremote.extension.hawkbit.manager.resource.*;
import org.openremote.extension.hawkbit.model.FirmwareMetaItemType;
import org.openremote.extension.hawkbit.model.hawkbit.MetadataUpdateRequest;
import org.openremote.extension.hawkbit.model.hawkbit.Target;
import org.openremote.extension.hawkbit.model.hawkbit.TargetCreateRequest;
import org.openremote.extension.hawkbit.model.hawkbit.TargetMetadata;
import org.openremote.extension.hawkbit.model.hawkbit.TargetUpdateRequest;
import org.openremote.manager.asset.AssetProcessingService;
import org.openremote.manager.event.ClientEventService;
import org.openremote.manager.security.ManagerIdentityService;
import org.openremote.manager.web.ManagerWebService;
import org.openremote.model.Container;
import org.openremote.model.ContainerService;
import org.openremote.model.asset.Asset;
import org.openremote.model.asset.AssetEvent;
import org.openremote.model.asset.AssetTypeInfo;
import org.openremote.model.attribute.Attribute;
import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.attribute.MetaMap;
import org.openremote.model.syslog.SyslogCategory;
import org.openremote.model.util.TextUtil;
import org.openremote.model.util.ValueUtil;
import org.openremote.model.value.ValueType;

/**
 * Connects the manager to the hawkBit Management API and keeps OpenRemote assets marked for
 * firmware management synchronized with hawkBit targets and metadata.
 */
public class HawkbitFirmwareService implements ContainerService {
  /**
   * hawkBit integration is currently limited to a single realm, this is due to hawkBit's tenancy
   * model being difficult to work with because of the authentication/security mechanisms that are
   * in place.
   */
  public static final String HAWKBIT_REALM = "HAWKBIT_REALM";

  public static final String HAWKBIT_REALM_DEFAULT = "master";

  public static final String HAWKBIT_USERNAME = "HAWKBIT_USERNAME";
  public static final String HAWKBIT_USERNAME_DEFAULT = "hawkbit";
  public static final String HAWKBIT_PASSWORD = "HAWKBIT_PASSWORD";
  public static final String HAWKBIT_PASSWORD_DEFAULT = "hawkbit";

  public static final String HAWKBIT_MANAGEMENT_API_URL = "HAWKBIT_MANAGEMENT_API_URL";
  public static final String HAWKBIT_MANAGEMENT_API_URL_DEFAULT =
      "http://localhost:8083/hawkbit/rest/v1";

  public static final int CONNECTION_POOL_SIZE = 10;
  public static final int CONNECTION_TIMEOUT_MILLISECONDS = 10000;

  public static final String MANAGED_BY_METADATA_KEY = "managedBy";
  public static final String MANAGED_BY_METADATA_VALUE = "openremote";

  private static final Logger LOG = SyslogCategory.getLogger(API, HawkbitFirmwareService.class);

  // ensureTarget holds one of these per controllerId, so callers in this manager never create the
  // same target at the same time.
  private final Object[] targetLocks = new Object[64];

  {
    Arrays.setAll(targetLocks, i -> new Object());
  }

  protected ResteasyClient client;

  protected String hawkbitRealm;
  protected ClientEventService clientEventService;
  protected AssetProcessingService assetProcessingService;
  protected ExecutorService executorService;

  protected HawkbitTargetsClient targets;
  protected HawkbitDistributionSetsClient distributionSets;
  protected HawkbitDistributionSetTypesClient distributionSetTypes;
  protected HawkbitSoftwareModulesClient softwareModules;
  protected HawkbitSoftwareModuleTypesClient softwareModuleTypes;
  protected HawkbitRolloutsClient rollouts;
  protected HawkbitTargetFiltersClient targetFilters;

  @Override
  public void init(Container container) throws Exception {
    clientEventService = container.getService(ClientEventService.class);
    assetProcessingService = container.getService(AssetProcessingService.class);
    executorService = container.getExecutor();
    TimerService timerService = container.getService(TimerService.class);
    ManagerIdentityService identityService = container.getService(ManagerIdentityService.class);

    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new TargetResourceImpl(timerService, identityService, this));
    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new DistributionSetResourceImpl(timerService, identityService, this));
    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new DistributionSetTypeResourceImpl(timerService, identityService, this));
    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new SoftwareModuleResourceImpl(timerService, identityService, this));
    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new SoftwareModuleTypeResourceImpl(timerService, identityService, this));
    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new RolloutResourceImpl(timerService, identityService, this));
    container
        .getService(ManagerWebService.class)
        .addApiSingleton(new TargetFilterResourceImpl(timerService, identityService, this));
  }

  @Override
  public void start(Container container) throws Exception {
    String hawkbitURI =
        getString(
            container.getConfig(), HAWKBIT_MANAGEMENT_API_URL, HAWKBIT_MANAGEMENT_API_URL_DEFAULT);

    if (TextUtil.isNullOrEmpty(hawkbitURI)) {
      hawkbitURI = HAWKBIT_MANAGEMENT_API_URL_DEFAULT;
    }

    if (HAWKBIT_MANAGEMENT_API_URL_DEFAULT.equals(hawkbitURI)) {
      LOG.fine(
          HAWKBIT_MANAGEMENT_API_URL
              + " not configured, using default="
              + HAWKBIT_MANAGEMENT_API_URL_DEFAULT);
    }

    URI uri;

    try {
      uri = new URI(hawkbitURI);
    } catch (URISyntaxException e) {
      LOG.log(Level.SEVERE, "Invalid " + HAWKBIT_MANAGEMENT_API_URL + " value", e);
      throw e;
    }

    String hawkbitUsername =
        getString(container.getConfig(), HAWKBIT_USERNAME, HAWKBIT_USERNAME_DEFAULT);
    String hawkbitPassword =
        getString(container.getConfig(), HAWKBIT_PASSWORD, HAWKBIT_PASSWORD_DEFAULT);

    hawkbitRealm = getString(container.getConfig(), HAWKBIT_REALM, HAWKBIT_REALM_DEFAULT);

    client =
        WebTargetBuilder.createClient(
            org.openremote.container.Container.EXECUTOR,
            CONNECTION_POOL_SIZE,
            CONNECTION_TIMEOUT_MILLISECONDS,
            resteasyClientBuilder -> {
              ResteasyJackson2Provider provider = new ResteasyJackson2Provider();
              provider.setMapper(ValueUtil.JSON);
              resteasyClientBuilder.register(provider);
              resteasyClientBuilder.register(MultipartFormDataWriter.class);
              return resteasyClientBuilder;
            });

    ResteasyWebTarget webTarget = new WebTargetBuilder(client, uri).build();
    webTarget.register(
        (ClientRequestFilter)
            requestContext ->
                requestContext
                    .getHeaders()
                    .putSingle(
                        HttpHeaders.AUTHORIZATION,
                        HawkbitBasicAuth.buildAuthorizationHeader(
                            hawkbitUsername, hawkbitPassword)));

    targets = webTarget.proxy(HawkbitTargetsClient.class);
    distributionSets = webTarget.proxy(HawkbitDistributionSetsClient.class);
    distributionSetTypes = webTarget.proxy(HawkbitDistributionSetTypesClient.class);
    softwareModules = webTarget.proxy(HawkbitSoftwareModulesClient.class);
    softwareModuleTypes = webTarget.proxy(HawkbitSoftwareModuleTypesClient.class);
    rollouts = webTarget.proxy(HawkbitRolloutsClient.class);
    targetFilters = webTarget.proxy(HawkbitTargetFiltersClient.class);

    clientEventService.addSubscription(AssetEvent.class, null, this::onAssetChange);

    clientEventService.addSubscription(AttributeEvent.class, null, this::onAttributeChange);

    LOG.info("Started hawkBit firmware service uri=" + uri + ", realm=" + hawkbitRealm);
  }

  @Override
  public void stop(Container container) throws Exception {
    if (client != null) {
      client.close();
      client = null;
    }
  }

  protected void onAssetChange(AssetEvent assetEvent) {
    if (!Objects.equals(assetEvent.getRealm(), hawkbitRealm)) {
      return;
    }

    executorService.submit(() -> handleAssetChange(assetEvent));
  }

  protected void onAttributeChange(AttributeEvent attributeEvent) {
    if (!Objects.equals(attributeEvent.getRealm(), hawkbitRealm)) {
      return;
    }

    executorService.submit(() -> handleAttributeChange(attributeEvent));
  }

  /**
   * Handles a metadata sync for a single attribute.
   *
   * <p>Removing the {@code firmwareMetadata} meta item is non-destructive: the attribute simply
   * stops synchronizing and the existing hawkBit metadata entry is left in place. Deleting the
   * attribute itself removes the matching metadata entry when the target is OpenRemote-owned, even
   * if the meta item was previously removed.
   */
  protected void handleAttributeChange(AttributeEvent attributeEvent) {
    if (MANAGED_BY_METADATA_KEY.equals(attributeEvent.getName())) {
      // This key is reserved for target ownership and must not be changed by an asset attribute.
      return;
    }

    if (attributeEvent.isDeleted()) {
      // The firmwareMetadata flag may already have been removed before the attribute is deleted.
      if (isTargetManagedByOpenRemote(attributeEvent.getId())) {
        deleteTargetMetadata(attributeEvent.getId(), attributeEvent.getName());
      }
      return;
    }

    if (!hasMetadataFlag(
        attributeEvent.getAssetType(), attributeEvent.getName(), attributeEvent.getMeta())) {
      // The attribute is no longer (or was never) marked as firmware metadata; stop synchronizing
      // without touching what is already in hawkBit.
      return;
    }

    if (!isTargetManagedByOpenRemote(attributeEvent.getId())) {
      return;
    }

    syncTargetMetadataValue(
        attributeEvent.getId(), attributeEvent.getName(), attributeEvent.getValue().orElse(null));
  }

  /**
   * Handles a target sync for a single asset.
   *
   * <p>Removing the {@code firmwareTarget} meta item is non-destructive: the asset simply stops
   * synchronizing and the existing hawkBit target is left in place. Deleting the asset deletes the
   * hawkBit target only if its ownership marker still identifies OpenRemote.
   */
  protected void handleAssetChange(AssetEvent assetEvent) {
    Asset<?> asset = assetEvent.getAsset();
    String controllerId = asset.getId();

    if (assetEvent.getCause() == AssetEvent.Cause.DELETE) {
      // Ownership stays in hawkBit even when firmwareTarget has already been removed.
      if (isTargetManagedByOpenRemote(controllerId)) {
        deleteTarget(controllerId);
      }
      return;
    }

    Optional<Attribute<?>> targetInfoAttribute = getTargetInfoAttribute(asset);

    if (targetInfoAttribute.isEmpty()) {
      // The asset is no longer (or was never) marked as a firmware target; stop synchronizing
      // without touching what is already in hawkBit.
      return;
    }

    String attributeName = targetInfoAttribute.get().getName();
    Target target = null;

    LOG.fine(
        "Processing hawkBit target sync cause="
            + assetEvent.getCause()
            + ", assetId="
            + asset.getId());

    switch (assetEvent.getCause()) {
      case CREATE:
      case UPDATE:
        target = ensureTarget(asset);
        break;
      default:
        break;
    }

    if (target != null) {
      updateTargetInfoForAttribute(asset, attributeName, target);
      syncTargetMetadata(asset);
    }
  }

  /**
   * Returns the OpenRemote-owned hawkBit target of an asset, creating it first if it does not exist
   * yet. A new target gets a security token generated by hawkBit and is marked as owned by
   * OpenRemote. Safe to call from several threads for the same asset: calls in this manager are
   * serialized, and a target created by someone else in the meantime is treated as existing.
   *
   * @return the target, or {@code null} if the asset is not in the hawkBit realm, if the target
   *     exists but is not owned by OpenRemote, or if hawkBit cannot be reached or refuses the
   *     request
   */
  public Target ensureTarget(Asset<?> asset) {
    if (!isInHawkbitRealm(asset)) {
      return null;
    }
    String controllerId = asset.getId();
    synchronized (targetLocks[Math.floorMod(controllerId.hashCode(), targetLocks.length)]) {
      Target target;
      try {
        target = getTarget(controllerId);
      } catch (Exception e) {
        LOG.log(Level.WARNING, "hawkBit target lookup failed id=" + controllerId, e);
        return null;
      }

      if (target == null) {
        LOG.fine("hawkBit target missing id=" + controllerId + ", creating");
        target = createTarget(asset);
        if (target != null) {
          if (!putTargetMetadata(
              controllerId, MANAGED_BY_METADATA_KEY, MANAGED_BY_METADATA_VALUE)) {
            // Do not leave a target that cannot later be identified as OpenRemote-owned.
            deleteTarget(controllerId);
            return null;
          }
          return target;
        }
        // Creating fails with 409 Conflict if the target was created elsewhere since the lookup.
        try {
          target = getTarget(controllerId);
        } catch (Exception e) {
          LOG.log(Level.WARNING, "hawkBit target lookup failed id=" + controllerId, e);
          return null;
        }
        if (target == null) {
          return null;
        }
      }

      if (!isTargetManagedByOpenRemote(controllerId)) {
        LOG.warning("Skipping unowned hawkBit target id=" + controllerId);
        return null;
      }
      LOG.fine("hawkBit target exists id=" + controllerId);
      return target;
    }
  }

  /** Synchronizes all asset attributes marked as firmware metadata to the hawkBit target. */
  public void syncTargetMetadata(Asset<?> asset) {
    String controllerId = asset.getId();
    for (Attribute<?> attribute : asset.getAttributes().values()) {
      if (MANAGED_BY_METADATA_KEY.equals(attribute.getName())) {
        continue;
      }
      if (!hasMetadataFlag(asset.getType(), attribute.getName(), attribute.getMeta())) {
        continue;
      }

      syncTargetMetadataValue(controllerId, attribute.getName(), attribute.getValue().orElse(null));
    }
  }

  /**
   * Synchronizes a single metadata value to the hawkBit target. Deletes the metadata entry when the
   * value is empty or {@code null}.
   */
  public void syncTargetMetadataValue(String controllerId, String key, Object value) {
    if (MANAGED_BY_METADATA_KEY.equals(key)) {
      LOG.warning("Cannot sync reserved hawkBit metadata key=" + key + ", id=" + controllerId);
      return;
    }
    if (isEmptyAttributeValue(value)) {
      deleteTargetMetadata(controllerId, key);
      return;
    }

    Optional<String> metadataValue = ValueUtil.getStringCoerced(value);
    if (metadataValue.isEmpty()) {
      LOG.warning(
          "Cannot sync hawkBit metadata id="
              + controllerId
              + ", key="
              + key
              + ": value is not string-compatible");
      return;
    }

    updateTargetMetadata(controllerId, key, metadataValue.get());
  }

  /** Updates a single hawkBit target metadata entry. */
  public void updateTargetMetadata(String controllerId, String key, String value) {
    putTargetMetadata(controllerId, key, value);
  }

  /** Writes a metadata entry and reports whether hawkBit accepted it. */
  protected boolean putTargetMetadata(String controllerId, String key, String value) {
    try (Response response =
        targets.updateMetadata(controllerId, key, new MetadataUpdateRequest(value))) {
      if (response.getStatus() == Response.Status.NOT_FOUND.getStatusCode()) {
        LOG.fine("hawkBit target not found for metadata sync id=" + controllerId + ", key=" + key);
        return false;
      }
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        LOG.warning(
            "Failed to update hawkBit metadata id="
                + controllerId
                + ", key="
                + key
                + ", status="
                + response.getStatus());
        return false;
      }
      LOG.fine("Updated hawkBit metadata id=" + controllerId + ", key=" + key);
      return true;
    } catch (Exception e) {
      LOG.log(
          Level.WARNING,
          "Failed to update hawkBit metadata id=" + controllerId + ", key=" + key,
          e);
      return false;
    }
  }

  /**
   * Only a Hawkbit target explicitly marked by OpenRemote may be changed by asset synchronization.
   */
  protected boolean isTargetManagedByOpenRemote(String controllerId) {
    try (Response response = targets.getMetadata(controllerId, MANAGED_BY_METADATA_KEY)) {
      if (response.getStatus() == Response.Status.NOT_FOUND.getStatusCode()) {
        return false;
      }
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        LOG.warning(
            "Failed to check hawkBit target ownership id="
                + controllerId
                + ", status="
                + response.getStatus());
        return false;
      }
      TargetMetadata metadata = response.readEntity(TargetMetadata.class);
      return metadata != null
          && MANAGED_BY_METADATA_KEY.equals(metadata.key())
          && MANAGED_BY_METADATA_VALUE.equals(metadata.value());
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Failed to check hawkBit target ownership id=" + controllerId, e);
      return false;
    }
  }

  /** Deletes a single hawkBit target metadata entry. */
  public void deleteTargetMetadata(String controllerId, String key) {
    try (Response response = targets.deleteMetadata(controllerId, key)) {
      if (response.getStatus() == Response.Status.NOT_FOUND.getStatusCode()) {
        LOG.fine("hawkBit metadata not found for delete id=" + controllerId + ", key=" + key);
        return;
      }
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        LOG.warning(
            "Failed to delete hawkBit metadata id="
                + controllerId
                + ", key="
                + key
                + ", status="
                + response.getStatus());
        return;
      }
      LOG.fine("Deleted hawkBit metadata id=" + controllerId + ", key=" + key);
    } catch (Exception e) {
      LOG.log(
          Level.WARNING,
          "Failed to delete hawkBit metadata id=" + controllerId + ", key=" + key,
          e);
    }
  }

  protected TargetCreateRequest buildTargetCreateRequest(Asset<?> asset, String securityToken) {
    String controllerId = asset.getId();
    String targetName = asset.getAssetType() + "-" + controllerId;
    String targetDescription = "assetId=" + asset.getId() + "; realm=" + asset.getRealm();
    return new TargetCreateRequest(controllerId, targetName, targetDescription, securityToken);
  }

  /**
   * Creates a hawkBit target for an asset. The security token is omitted so hawkBit can generate
   * one. The target is not marked as owned by OpenRemote; use {@link #ensureTarget(Asset)} to get
   * the target of a synchronized asset.
   */
  public Target createTarget(Asset<?> asset) {
    return createTarget(asset, null);
  }

  /**
   * Creates a hawkBit target for an asset using an optional security token. If {@code
   * securityToken} is {@code null}, hawkBit can generate one. The target is not marked as owned by
   * OpenRemote; use {@link #ensureTarget(Asset)} to get the target of a synchronized asset.
   */
  public Target createTarget(Asset<?> asset, String securityToken) {
    if (!isInHawkbitRealm(asset)) {
      return null;
    }
    return createTarget(buildTargetCreateRequest(asset, securityToken));
  }

  /**
   * Creates a hawkBit target from a create request. Returns {@code null} if creation fails or
   * hawkBit returns no target.
   */
  public Target createTarget(TargetCreateRequest target) {
    LOG.fine("Creating hawkBit target id=" + target.controllerId());
    try (Response response = targets.create(new TargetCreateRequest[] {target})) {
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        LOG.warning(
            "Failed to create hawkBit target id="
                + target.controllerId()
                + ", status="
                + response.getStatus());
        return null;
      }
      Target[] created = response.readEntity(Target[].class);
      if (created == null || created.length == 0) {
        LOG.warning("hawkBit create returned no targets id=" + target.controllerId());
        return null;
      }
      LOG.info("Created hawkBit target id=" + created[0].controllerId());
      return created[0];
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Failed to create hawkBit target id=" + target.controllerId(), e);
      return null;
    }
  }

  /**
   * Creates or updates a hawkBit target for an asset.
   *
   * @deprecated Use {@link #ensureTarget(Asset)} and the security token of the returned target.
   *     This method can conflict with asset synchronization creating the same target, and a target
   *     it creates is not marked as owned by OpenRemote, so it is never synchronized.
   */
  @Deprecated
  public Target createUpdateTarget(Asset<?> asset, String securityToken) {
    if (!isInHawkbitRealm(asset)) {
      return null;
    }
    String controllerId = asset.getId();
    Target existingTarget;
    try {
      existingTarget = getTarget(controllerId);
    } catch (Exception e) {
      LOG.log(
          Level.WARNING,
          "hawkBit target lookup failed id=" + controllerId + ", skipping create/update",
          e);
      return null;
    }

    if (existingTarget != null) {
      LOG.fine("hawkBit target exists id=" + controllerId + ", updating");
      return updateTarget(controllerId, new TargetUpdateRequest(null, null, securityToken));
    }

    LOG.fine("hawkBit target missing id=" + controllerId + ", creating");
    return createTarget(asset, securityToken);
  }

  /**
   * Updates a hawkBit target by controllerId. Returns {@code null} if the target is missing or the
   * update fails.
   */
  public Target updateTarget(String controllerId, TargetUpdateRequest target) {
    LOG.fine("Updating hawkBit target id=" + controllerId);
    try (Response response = targets.update(controllerId, target)) {
      if (response.getStatus() == Response.Status.NOT_FOUND.getStatusCode()) {
        LOG.fine("hawkBit target not found for update id=" + controllerId);
        return null;
      }
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        LOG.warning(
            "Failed to update hawkBit target id="
                + controllerId
                + ", status="
                + response.getStatus());
        return null;
      }
      Target updated =
          response.hasEntity() ? response.readEntity(Target.class) : getTarget(controllerId);
      if (updated == null) {
        LOG.info("Updated hawkBit target id=" + controllerId);
        return null;
      }
      LOG.info("Updated hawkBit target id=" + updated.controllerId());
      return updated;
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Failed to update hawkBit target id=" + controllerId, e);
      return null;
    }
  }

  /** Deletes a hawkBit target by controllerId. */
  public void deleteTarget(String controllerId) {
    try (Response response = targets.delete(controllerId)) {
      if (response.getStatus() == Response.Status.NOT_FOUND.getStatusCode()) {
        LOG.fine("hawkBit target not found for delete id=" + controllerId);
        return;
      }
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        LOG.warning(
            "Failed to delete hawkBit target id="
                + controllerId
                + ", status="
                + response.getStatus());
        return;
      }
      LOG.info("Deleted hawkBit target id=" + controllerId);
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Failed to delete hawkBit target id=" + controllerId, e);
    }
  }

  protected void updateTargetInfoForAttribute(Asset<?> asset, String attributeName, Target target) {
    try {
      Map<String, String> targetInfo = new LinkedHashMap<>();
      targetInfo.put("controllerId", target.controllerId());
      String newValueJson = ValueUtil.asJSON(targetInfo).orElse(null);

      assetProcessingService.sendAttributeEvent(
          new AttributeEvent(asset.getId(), attributeName, newValueJson),
          getClass().getSimpleName());
    } catch (Exception e) {
      LOG.log(Level.WARNING, "Failed to update firmware target info assetId=" + asset.getId(), e);
    }
  }

  /**
   * Queries hawkBit for a target by controllerId. Returns {@code null} if the target is not found
   * (404).
   */
  public Target getTarget(String controllerId) {
    try (Response response = targets.get(controllerId)) {
      if (response.getStatus() == Response.Status.NOT_FOUND.getStatusCode()) {
        return null;
      }
      if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
        throw new WebApplicationException(
            "hawkBit target request failed with status " + response.getStatus(),
            response.getStatus());
      }
      return response.readEntity(Target.class);
    }
  }

  protected Optional<Attribute<?>> getTargetInfoAttribute(Asset<?> asset) {
    List<Attribute<?>> matchingAttributes =
        asset.getAttributes().values().stream()
            .filter(attribute -> hasTargetInfoFlag(attribute.getMeta()))
            .toList();

    if (matchingAttributes.isEmpty()) {
      return Optional.empty();
    }

    if (matchingAttributes.size() > 1) {
      LOG.warning("Multiple firmware target attributes assetId=" + asset.getId());
      return Optional.empty();
    }

    Attribute<?> attribute = matchingAttributes.getFirst();

    if (!Objects.equals(attribute.getType(), ValueType.TEXT)) {
      LOG.severe(
          "Invalid firmware target attribute assetId="
              + asset.getId()
              + ", attribute="
              + attribute.getName()
              + ", expectedType="
              + ValueType.TEXT.getName()
              + ", actualType="
              + (attribute.getType() == null ? "undefined" : attribute.getType().getName()));
      return Optional.empty();
    }

    return Optional.of(attribute);
  }

  protected boolean hasMetadataFlag(String assetType, String attributeName, MetaMap meta) {
    if (hasMetadataMetaFlag(meta)) {
      return true;
    }

    if (assetType == null) {
      return false;
    }

    Optional<AssetTypeInfo> assetTypeInfo = ValueUtil.getAssetInfo(assetType);
    return assetTypeInfo
        .map(
            typeInfo ->
                typeInfo.getAttributeDescriptors().values().stream()
                    .filter(
                        attributeDescriptor ->
                            Objects.equals(attributeDescriptor.getName(), attributeName))
                    .anyMatch(
                        attributeDescriptor -> hasMetadataMetaFlag(attributeDescriptor.getMeta())))
        .orElse(false);
  }

  protected boolean hasMetadataMetaFlag(MetaMap meta) {
    return meta != null
        && meta.get(FirmwareMetaItemType.FIRMWARE_METADATA)
            .flatMap(metaItem -> metaItem.getValue(Boolean.class))
            .orElse(false);
  }

  protected boolean hasTargetInfoFlag(MetaMap meta) {
    return meta != null
        && meta.get(FirmwareMetaItemType.FIRMWARE_TARGET)
            .flatMap(metaItem -> metaItem.getValue(Boolean.class))
            .orElse(false);
  }

  protected boolean isEmptyAttributeValue(Object value) {
    return value == null || ValueUtil.getStringCoerced(value).map(String::isEmpty).orElse(false);
  }

  /** Targets are only managed for assets in the configured hawkBit realm. */
  protected boolean isInHawkbitRealm(Asset<?> asset) {
    if (!Objects.equals(asset.getRealm(), hawkbitRealm)) {
      LOG.warning(
          "Asset realm="
              + asset.getRealm()
              + " is not the hawkBit realm="
              + hawkbitRealm
              + ", skipping hawkBit target id="
              + asset.getId());
      return false;
    }
    return true;
  }

  /** Returns the realm this service is bound to. Firmware endpoints are scoped to it. */
  public String getRealm() {
    return hawkbitRealm;
  }

  /** Returns the hawkBit targets client. */
  public HawkbitTargetsClient targets() {
    return targets;
  }

  /** Returns the hawkBit distribution sets client. */
  public HawkbitDistributionSetsClient distributionSets() {
    return distributionSets;
  }

  /** Returns the hawkBit distribution set types client. */
  public HawkbitDistributionSetTypesClient distributionSetTypes() {
    return distributionSetTypes;
  }

  /** Returns the hawkBit software modules client. */
  public HawkbitSoftwareModulesClient softwareModules() {
    return softwareModules;
  }

  /** Returns the hawkBit software module types client. */
  public HawkbitSoftwareModuleTypesClient softwareModuleTypes() {
    return softwareModuleTypes;
  }

  /** Returns the hawkBit rollouts client. */
  public HawkbitRolloutsClient rollouts() {
    return rollouts;
  }

  /** Returns the hawkBit target filters client. */
  public HawkbitTargetFiltersClient targetFilters() {
    return targetFilters;
  }
}
