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
package org.openremote.extension.ems.manager;

import static org.openremote.container.persistence.PersistenceService.PERSISTENCE_TOPIC;
import static org.openremote.container.persistence.PersistenceService.isPersistenceEventForEntityType;
import static org.openremote.manager.gateway.GatewayService.isNotForGateway;
import static org.openremote.model.syslog.SyslogCategory.DATA;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.text.SimpleDateFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.camel.builder.RouteBuilder;
import org.openremote.container.message.MessageBrokerService;
import org.openremote.container.timer.TimerService;
import org.openremote.extension.ems.agent.EmsDistroEnergyAsset;
import org.openremote.extension.ems.agent.EmsElectricityBatteryAsset;
import org.openremote.extension.ems.agent.EmsEnergyOptimisationAsset;
import org.openremote.extension.ems.agent.EmsGOPACSAsset;
import org.openremote.extension.ems.manager.distroenergy.DistroEnergyHandler;
import org.openremote.extension.ems.manager.distroenergy.DistroGopacsHandler;
import org.openremote.extension.ems.manager.gopacs.GOPACSHandler;
import org.openremote.extension.ems.manager.gopacs.GOPACSRedispatchHandler;
import org.openremote.manager.asset.AssetProcessingService;
import org.openremote.manager.asset.AssetStorageService;
import org.openremote.manager.datapoint.AssetDatapointService;
import org.openremote.manager.datapoint.AssetPredictedDatapointService;
import org.openremote.manager.event.ClientEventService;
import org.openremote.manager.gateway.GatewayService;
import org.openremote.model.Container;
import org.openremote.model.ContainerService;
import org.openremote.model.PersistenceEvent;
import org.openremote.model.asset.Asset;
import org.openremote.model.asset.AssetFilter;
import org.openremote.model.attribute.Attribute;
import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.attribute.AttributeRef;
import org.openremote.model.datapoint.ValueDatapoint;
import org.openremote.model.datapoint.query.AssetDatapointAllQuery;
import org.openremote.model.query.AssetQuery;
import org.openremote.model.syslog.SyslogCategory;
import org.openremote.model.value.AttributeDescriptor;

public class EmsOptimisationService extends RouteBuilder implements ContainerService {

  protected static final Logger LOG =
      SyslogCategory.getLogger(DATA, EmsOptimisationService.class.getName());
  protected Services services;

  /**
   * Announcement inputs of the Distro GOPACS order handler, copied from the {@link EmsGOPACSAsset}
   * that shares the Distro asset's parent. The GOPACS asset stays the only place they are edited.
   */
  protected static final Map<AttributeDescriptor<?>, AttributeDescriptor<?>>
      GOPACS_TO_DISTRO_INPUTS =
          Map.of(
              EmsGOPACSAsset.CONTRACTED_EAN, EmsDistroEnergyAsset.GOPACS_EAN,
              EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_ID,
                  EmsDistroEnergyAsset.GOPACS_ANNOUNCEMENT_ID,
              EmsGOPACSAsset.REDISPATCH_START_TIME, EmsDistroEnergyAsset.GOPACS_START_TIME,
              EmsGOPACSAsset.REDISPATCH_END_TIME, EmsDistroEnergyAsset.GOPACS_END_TIME,
              EmsGOPACSAsset.REDISPATCH_BID_VALIDITY_END,
                  EmsDistroEnergyAsset.GOPACS_BID_VALIDITY_END,
              EmsGOPACSAsset.REDISPATCH_EAN_EFFECTIVITY,
                  EmsDistroEnergyAsset.GOPACS_EAN_EFFECTIVITY);

  /** Attributes of an {@link EmsGOPACSAsset} that start, restart or stop its handlers. */
  private static final Set<String> GOPACS_LIFECYCLE_ATTRIBUTES =
      Set.of(
          EmsGOPACSAsset.CONTRACTED_EAN.getName(),
          EmsGOPACSAsset.CLIENT_ID.getName(),
          EmsGOPACSAsset.CLIENT_SECRET.getName(),
          EmsGOPACSAsset.PRIVATE_KEY.getName(),
          EmsGOPACSAsset.REDISPATCH_ENABLED.getName(),
          EmsGOPACSAsset.REDISPATCH_API_KEY.getName());

  protected GOPACSHandler.Factory gopacsHandlerFactory;
  protected GOPACSRedispatchHandler.Factory gopacsRedispatchHandlerFactory;
  protected DistroEnergyHandler.Factory distroEnergyHandlerFactory;
  protected DistroGopacsHandler.Factory distroGopacsHandlerFactory;

  private final Map<String, ScheduledFuture<?>> energyOptimisationAssetsMap =
      new ConcurrentHashMap<>();
  private final Map<String, Long> energyOptimisationTimersMap = new HashMap<>();
  // Read and written from the persistence route, the attribute event subscription and the container
  // stop thread, and iterated while entries are removed, so a plain HashMap is not enough.
  private final Map<String, GOPACSHandler> gopacsHandlerMap = new ConcurrentHashMap<>();
  private final Map<String, GOPACSRedispatchHandler> gopacsRedispatchHandlerMap =
      new ConcurrentHashMap<>();
  // Every save of a GOPACS asset reaches this service twice, over two threads: once as a
  // persistence event and once as the attribute events AssetStorageService raises from it. Held
  // across a whole transition so the two cannot interleave their stop/start pairs and leave a
  // handler registered over a live one that never gets undeployed.
  private final Object gopacsLifecycleLock = new Object();

  // Keyed by asset id rather than portfolio: unlike GOPACS there is no external routing key, and
  // the asset id stays stable when the portfolio is edited. Only touched under the lock, which a
  // save needs for the same reason as gopacsLifecycleLock.
  private final Map<String, DistroEnergyHandler> distroEnergyHandlerMap = new HashMap<>();
  private final Object distroEnergyLifecycleLock = new Object();
  // Keyed by asset id. Reconciled from the persistence route and the attribute event subscription,
  // so the check-then-start runs under a lock for the same reason as gopacsLifecycleLock.
  private final Map<String, DistroGopacsHandler> distroGopacsHandlerMap = new ConcurrentHashMap<>();
  private final Object distroGopacsLifecycleLock = new Object();

  @SuppressWarnings("unchecked")
  @Override
  public void configure() throws Exception {
    from(PERSISTENCE_TOPIC)
        .routeId("Persistence-EmsEnergyOptimisation")
        .filter(isPersistenceEventForEntityType(Asset.class))
        .filter(isNotForGateway(services.getGatewayService()))
        .process(exchange -> processAssetChange(exchange.getIn().getBody(PersistenceEvent.class)));
  }

  @Override
  public void init(Container container) throws Exception {
    services =
        Services.builder()
            .withAssetDatapointService(container.getService(AssetDatapointService.class))
            .withAssetPredictedDatapointService(
                container.getService(AssetPredictedDatapointService.class))
            .withAssetProcessingService(container.getService(AssetProcessingService.class))
            .withAssetStorageService(container.getService(AssetStorageService.class))
            .withClientEventService(container.getService(ClientEventService.class))
            .withGatewayService(container.getService(GatewayService.class))
            .withMessageBrokerService(container.getService(MessageBrokerService.class))
            .withScheduledExecutorService(container.getScheduledExecutor())
            .withTimerService(container.getService(TimerService.class))
            .build();

    gopacsHandlerFactory = new GOPACSHandler.Factory(container);
    gopacsRedispatchHandlerFactory = new GOPACSRedispatchHandler.Factory(container);
    distroEnergyHandlerFactory = new DistroEnergyHandler.Factory(container);
    distroGopacsHandlerFactory = new DistroGopacsHandler.Factory(container);
  }

  @Override
  public void start(Container container) throws Exception {
    // Add service
    services.getMessageBrokerService().getContext().addRoutes(this);

    // List of asset types that are part of the core EMS service
    String[] assetTypes = {
      EmsElectricityBatteryAsset.DESCRIPTOR.getName(),
      EmsEnergyOptimisationAsset.DESCRIPTOR.getName(),
      EmsGOPACSAsset.DESCRIPTOR.getName(),
      EmsDistroEnergyAsset.DESCRIPTOR.getName(),
    };

    // Listen to attribute events of listed asset types
    services
        .getClientEventService()
        .addSubscription(
            AttributeEvent.class,
            new AssetFilter<AttributeEvent>().setAssetTypes(assetTypes),
            this::processAttributeEvent);
  }

  @Override
  public void stop(Container container) throws Exception {
    synchronized (gopacsLifecycleLock) {
      gopacsHandlerMap.forEach((ean, handler) -> handler.undeploy());
      gopacsHandlerMap.clear();
      gopacsRedispatchHandlerMap.forEach((ean, handler) -> handler.stopPolling());
      gopacsRedispatchHandlerMap.clear();
    }
    synchronized (distroEnergyLifecycleLock) {
      distroEnergyHandlerMap.forEach((assetId, handler) -> handler.undeploy());
      distroEnergyHandlerMap.clear();
    }
    synchronized (distroGopacsLifecycleLock) {
      // Open orders stay at Distro: the next start restores and keeps tracking them.
      distroGopacsHandlerMap.forEach((assetId, handler) -> handler.undeploy(false));
      distroGopacsHandlerMap.clear();
    }
    energyOptimisationAssetsMap.forEach((assetId, scheduledFuture) -> stopOptimisation(assetId));
    energyOptimisationTimersMap.clear();
  }

  @Override
  public void startProducers(Container container) {
    // Find all energy optimization assets
    List<EmsEnergyOptimisationAsset> energyOptimisationAssets =
        services
            .getAssetStorageService()
            .findAll(new AssetQuery().types(EmsEnergyOptimisationAsset.class))
            .stream()
            .map(asset -> (EmsEnergyOptimisationAsset) asset)
            .toList();

    // Start optimization for enabled energy optimization assets
    if (!energyOptimisationAssets.isEmpty()) {
      List<String> enabledEnergyOptimisationAssetIds =
          energyOptimisationAssets.stream()
              .filter(
                  energyOptimisationAsset ->
                      services
                              .getGatewayService()
                              .getLocallyRegisteredGatewayId(energyOptimisationAsset.getId(), null)
                          == null)
              .filter(
                  energyOptimisationAsset ->
                      !energyOptimisationAsset.getOptimisationDisabled().orElse(false))
              .map(Asset::getId)
              .toList();

      LOG.info(
          String.format(
              "Number of enabled '%s' assets = %s",
              EmsEnergyOptimisationAsset.class.getSimpleName(),
              enabledEnergyOptimisationAssetIds.size()));

      enabledEnergyOptimisationAssetIds.forEach(this::startOptimisation);
    }

    // Start GOPACS handler for all GOPACS assets
    services
        .getAssetStorageService()
        .findAll(
            new AssetQuery()
                .types(EmsGOPACSAsset.class)
                .attributeName(EmsGOPACSAsset.CONTRACTED_EAN.getName()))
        .stream()
        .map(asset -> (EmsGOPACSAsset) asset)
        .forEach(
            asset -> {
              reconcileGopacsAsset(asset.getId());
              syncDistroGopacsInputsFrom(asset);
            });

    // Start Distro Energy handler for all Distro Energy assets
    services
        .getAssetStorageService()
        .findAll(
            new AssetQuery()
                .types(EmsDistroEnergyAsset.class)
                .attributeName(EmsDistroEnergyAsset.PORTFOLIO.getName()))
        .stream()
        .forEach(asset -> reconcileDistroEnergyHandler(asset.getId()));

    // Start Distro GOPACS order handler for every Distro Energy asset that has it enabled
    services
        .getAssetStorageService()
        .findAll(
            new AssetQuery()
                .types(EmsDistroEnergyAsset.class)
                .attributeName(EmsDistroEnergyAsset.GOPACS_ENABLED.getName()))
        .stream()
        .forEach(asset -> reconcileDistroGopacsHandler(asset.getId()));
  }

  private void startOptimisation(String assetId) {
    final Runnable command =
        () -> {
          try {
            runOptimisation(assetId);
          } catch (Exception e) {
            LOG.severe(
                String.format(
                    "assetType='%s', assetId='%s'; Failed to run energy optimization; Exception: %s",
                    EmsEnergyOptimisationAsset.class.getSimpleName(), assetId, e));
          }
        };

    ScheduledFuture<?> scheduledFuture =
        services.getScheduledExecutorService().scheduleAtFixedRate(command, 1, 1, TimeUnit.MINUTES);
    energyOptimisationAssetsMap.put(assetId, scheduledFuture);

    energyOptimisationTimersMap.put(assetId, 0L);
  }

  private void runOptimisation(String energyOptimisationAssetId) throws Exception {
    // Get latest asset from database
    EmsEnergyOptimisationAsset energyOptimisationAsset =
        (EmsEnergyOptimisationAsset)
            services.getAssetStorageService().find(energyOptimisationAssetId);

    if (energyOptimisationAsset == null) {
      return;
    }

    long currentTimeMillis = services.getTimerService().getCurrentTimeMillis();
    Long triggerTimeMillis = energyOptimisationTimersMap.get(energyOptimisationAssetId);

    // Update forecast attributes every 15 minutes
    if (triggerTimeMillis != null && currentTimeMillis > triggerTimeMillis) {
      // Convert milliseconds to date
      ZoneId zone = ZoneId.systemDefault();
      LocalDate previousDate =
          Instant.ofEpochMilli(triggerTimeMillis - 60000).atZone(zone).toLocalDate();
      LocalDate currentDate = Instant.ofEpochMilli(currentTimeMillis).atZone(zone).toLocalDate();

      // Update manual forecasts after midnight
      if (!currentDate.equals(previousDate)) {
        updatePowerLimitProfileManualForecasts(energyOptimisationAsset);
      }

      EmsGOPACSAsset gopacsAsset = getGopacsAsset(energyOptimisationAsset);

      // Update total forecasts
      updatePowerLimitProfileTotalForecasts(energyOptimisationAsset, gopacsAsset);

      // Update energy optimization asset attributes
      String[] energyOptimisationAssetAttributeNames =
          new String[] {
            EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL.getName(),
            EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_TOTAL.getName(),
            EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL.getName(),
            EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_TOTAL.getName(),
            EmsEnergyOptimisationAsset.TARIFF_EXPORT.getName(),
            EmsEnergyOptimisationAsset.TARIFF_IMPORT.getName()
          };

      updatePowerLimitProfileAttributes(
          energyOptimisationAsset, energyOptimisationAssetAttributeNames);

      if (gopacsAsset != null) {
        // Update GOPACS asset attributes
        String[] gopacsAttributeNames =
            new String[] {
              EmsGOPACSAsset.POWER_LIMIT_MAXIMUM_PROFILE_FLEX_ORDER.getName(),
              EmsGOPACSAsset.POWER_LIMIT_MINIMUM_PROFILE_FLEX_ORDER.getName()
            };

        updatePowerLimitProfileAttributes(gopacsAsset, gopacsAttributeNames);
      }

      // Calculate new trigger time
      triggerTimeMillis =
          currentTimeMillis - currentTimeMillis % (15 * 60 * 1000) + (15 * 60 * 1000);
      energyOptimisationTimersMap.put(energyOptimisationAssetId, triggerTimeMillis);
    }

    // Run selected optimization method
    String optimisationMethodName =
        energyOptimisationAsset
            .getOptimisationMethod()
            .orElse(EmsEnergyOptimisationAsset.OptimisationMethodValueType.None)
            .toString();
    OptimisationMethodsLoader optimisationMethodsLoader = new OptimisationMethodsLoader();
    optimisationMethodsLoader.runOptimisationMethod(
        optimisationMethodName, energyOptimisationAssetId, services);
  }

  private void stopOptimisation(String assetId) {
    ScheduledFuture<?> scheduledFuture = energyOptimisationAssetsMap.remove(assetId);
    energyOptimisationTimersMap.remove(assetId);

    if (scheduledFuture != null) {
      scheduledFuture.cancel(false);
    }

    services
        .getAssetPredictedDatapointService()
        .purgeValues(
            assetId, EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL.getName());
    services
        .getAssetPredictedDatapointService()
        .purgeValues(
            assetId, EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL.getName());
    services
        .getAssetPredictedDatapointService()
        .purgeValues(
            assetId, EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_TOTAL.getName());
    services
        .getAssetPredictedDatapointService()
        .purgeValues(
            assetId, EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_TOTAL.getName());
  }

  private void startGopacsHandler(
      String contractedEan, String realm, String assetId, GOPACSHandler.Credentials credentials) {
    if (contractedEan.isBlank()) {
      LOG.warning("Unable to deploy GOPACS because EAN is blank");
      return;
    }
    LOG.fine("Deploying GOPACS for EAN: " + contractedEan);
    // Registering over a live handler would leave the displaced one holding its endpoint and
    // client with no key left to stop it by, which is what happens when two assets share an EAN.
    stopGopacsHandler(contractedEan);
    GOPACSHandler handler;
    try {
      handler = gopacsHandlerFactory.createHandler(contractedEan, realm, assetId, credentials);
    } catch (Exception e) {
      // An unusable client. GOPACS stays down for this EAN, but this runs from start() too, so it
      // must not take down the rest of the EMS service.
      LOG.log(Level.SEVERE, "Failed to deploy GOPACS for EAN: " + contractedEan, e);
      return;
    }
    try {
      handler.deploy();
    } catch (Exception e) {
      LOG.log(Level.SEVERE, "Failed to deploy GOPACS endpoint for EAN: " + contractedEan, e);
      // Closes the client. Left unregistered so the next reconcile retries, instead of finding a
      // handler for this asset and leaving it in place without an endpoint.
      handler.undeploy();
      return;
    }
    gopacsHandlerMap.put(contractedEan, handler);
    LOG.fine("Deployed GOPACS for EAN: " + contractedEan);
  }

  private void stopGopacsHandler(String contractedEan) {
    GOPACSHandler existing = gopacsHandlerMap.get(contractedEan);
    if (existing != null) {
      existing.undeploy();
      gopacsHandlerMap.remove(contractedEan);
    }
  }

  /**
   * Undeploys every GOPACS handler deployed for the asset, whichever EAN it is registered under.
   */
  private void stopGopacsHandlersForAsset(String assetId) {
    gopacsHandlerMap
        .entrySet()
        .removeIf(
            entry -> {
              if (!assetId.equals(entry.getValue().getAssetId())) {
                return false;
              }
              entry.getValue().undeploy();
              return true;
            });
  }

  private void startRedispatchHandler(
      String contractedEan, String realm, String assetId, String apiKey) {
    if (contractedEan.isBlank()) {
      LOG.warning("Unable to start redispatch handler because EAN is blank");
      return;
    }
    LOG.fine("Starting redispatch handler for EAN: " + contractedEan);
    // Same reasoning as startGopacsHandler: the displaced poller would keep polling and never
    // close its client.
    stopRedispatchHandler(contractedEan);
    GOPACSRedispatchHandler handler;
    try {
      handler = gopacsRedispatchHandlerFactory.createHandler(contractedEan, realm, assetId, apiKey);
    } catch (Exception e) {
      // Same reasoning as startGopacsHandler: an unusable client must not fail start().
      LOG.log(Level.SEVERE, "Failed to start redispatch handler for EAN: " + contractedEan, e);
      return;
    }
    gopacsRedispatchHandlerMap.put(contractedEan, handler);
    handler.startPolling();
    LOG.fine("Started redispatch handler for EAN: " + contractedEan);
  }

  private void stopRedispatchHandler(String contractedEan) {
    GOPACSRedispatchHandler existing = gopacsRedispatchHandlerMap.get(contractedEan);
    if (existing != null) {
      existing.stopPolling();
      gopacsRedispatchHandlerMap.remove(contractedEan);
    }
  }

  /** Stops every redispatch poller started for the asset, whichever EAN it is registered under. */
  private void stopRedispatchHandlersForAsset(String assetId) {
    gopacsRedispatchHandlerMap
        .entrySet()
        .removeIf(
            entry -> {
              if (!assetId.equals(entry.getValue().getAssetId())) {
                return false;
              }
              entry.getValue().stopPolling();
              return true;
            });
  }

  /**
   * Brings the GOPACS handler and the redispatch poller for the asset in line with its saved state.
   * This is the only thing that starts or stops either of them for a live asset, so the persistence
   * event and the attribute events raised from the same save converge on one outcome instead of
   * each running their own stop/start pair.
   */
  private void reconcileGopacsAsset(String assetId) {
    synchronized (gopacsLifecycleLock) {
      EmsGOPACSAsset asset = findSaved(assetId, EmsGOPACSAsset.class);
      if (asset == null) {
        return;
      }
      reconcileGopacsHandler(asset);
      reconcileRedispatchHandler(asset);
    }
  }

  /**
   * The asset as saved now, or null once it is deleted, in which case its DELETE event stops the
   * handlers. The reconcile methods read it under their lifecycle lock: Core hands events to
   * subscribers on a thread pool, so an asset read before the lock can be older than the state
   * another thread already applied, and the thread that takes the lock last would roll the handlers
   * back to it.
   */
  private <T extends Asset<?>> T findSaved(String assetId, Class<T> type) {
    Asset<?> asset = services.getAssetStorageService().find(assetId);
    return type.isInstance(asset) ? type.cast(asset) : null;
  }

  /** Undeploys the GOPACS handler and the redispatch poller of a deleted asset. */
  private void stopGopacsAsset(String assetId) {
    synchronized (gopacsLifecycleLock) {
      stopGopacsHandlersForAsset(assetId);
      stopRedispatchHandlersForAsset(assetId);
    }
  }

  /**
   * Brings the GOPACS handler for the asset in line with its saved state: one handler under the
   * current EAN with the asset's own credentials, none while the EAN or a credential is blank. A
   * handler already deployed for this asset under that EAN with those credentials is left alone,
   * because redeploying drops its participant cache and every UFTP conversation waiting on a
   * delayed response or FlexOffer.
   */
  private void reconcileGopacsHandler(EmsGOPACSAsset asset) {
    String contractedEan = asset.getContractedEan().orElse("");
    GOPACSHandler.Credentials credentials = GOPACSHandler.Credentials.of(asset);
    GOPACSHandler current = gopacsHandlerMap.get(contractedEan);
    if (current != null
        && asset.getId().equals(current.getAssetId())
        && current.getCredentials().equals(credentials)) {
      return;
    }
    stopGopacsHandlersForAsset(asset.getId());
    List<String> missing =
        missingCredentials(
            asset,
            List.of(
                EmsGOPACSAsset.CLIENT_ID,
                EmsGOPACSAsset.CLIENT_SECRET,
                EmsGOPACSAsset.PRIVATE_KEY));
    if (!missing.isEmpty()) {
      LOG.warning(
          String.format(
              "Unable to deploy GOPACS for EAN '%s'; asset '%s' has no %s",
              contractedEan, asset.getId(), String.join(", ", missing)));
      return;
    }
    startGopacsHandler(contractedEan, asset.getRealm(), asset.getId(), credentials);
  }

  /**
   * Brings the redispatch poller for the asset in line with its saved state: one poller under the
   * current EAN with the asset's own API key when redispatch is enabled, none while it is disabled
   * or the API key is blank. A poller already running for this asset under that EAN with that API
   * key is left alone, because its announcement bookkeeping is in memory only and a restart would
   * re-record every open announcement in the history.
   */
  private void reconcileRedispatchHandler(EmsGOPACSAsset asset) {
    String contractedEan = asset.getContractedEan().orElse("");
    boolean enabled = asset.getRedispatchEnabled().orElse(false);
    String apiKey = asset.getRedispatchApiKey().orElse(null);
    GOPACSRedispatchHandler current = gopacsRedispatchHandlerMap.get(contractedEan);
    if (enabled
        && current != null
        && asset.getId().equals(current.getAssetId())
        && current.getApiKey().equals(apiKey)) {
      return;
    }
    stopRedispatchHandlersForAsset(asset.getId());
    if (!enabled) {
      return;
    }
    // Without it there is no EAN effectivity, and so no way to tell which announcements concern us.
    List<String> missing = missingCredentials(asset, List.of(EmsGOPACSAsset.REDISPATCH_API_KEY));
    if (!missing.isEmpty()) {
      LOG.warning(
          String.format(
              "redispatchEnabled is on but asset '%s' has no %s, not starting redispatch handler"
                  + " for EAN '%s'",
              asset.getId(), String.join(", ", missing), contractedEan));
      return;
    }
    startRedispatchHandler(contractedEan, asset.getRealm(), asset.getId(), apiKey);
  }

  /**
   * Brings the day-ahead handler for the asset in line with its saved state. A handler that already
   * submits the same parent's forecast under the same portfolio and client key is left alone, so
   * the persistence event and the attribute events of one save restart it at most once.
   */
  private void reconcileDistroEnergyHandler(String assetId) {
    synchronized (distroEnergyLifecycleLock) {
      EmsDistroEnergyAsset asset = findSaved(assetId, EmsDistroEnergyAsset.class);
      if (asset == null) {
        return;
      }
      DistroEnergyHandler running = distroEnergyHandlerMap.get(asset.getId());
      if (running != null && running.matches(asset)) {
        return;
      }
      stopDistroEnergyHandler(asset.getId());
      startDistroEnergyHandler(asset);
    }
  }

  // Only called from reconcileDistroEnergyHandler, under its lock.
  private void startDistroEnergyHandler(EmsDistroEnergyAsset distroEnergyAsset) {
    String assetId = distroEnergyAsset.getId();
    String portfolio = distroEnergyAsset.getPortfolio().orElse("");

    if (portfolio.isBlank()) {
      LOG.warning(
          "Unable to deploy Distro Energy because portfolio is blank for asset: " + assetId);
      return;
    }

    List<String> missing =
        missingCredentials(distroEnergyAsset, List.of(EmsDistroEnergyAsset.CLIENT_KEY));
    if (!missing.isEmpty()) {
      LOG.warning(
          String.format(
              "Unable to deploy Distro Energy for portfolio '%s'; asset '%s' has no %s",
              portfolio, assetId, String.join(", ", missing)));
      return;
    }

    // The forecast being submitted is the parent optimization asset's net power.
    String energyOptimisationAssetId = distroEnergyAsset.getParentId();
    if (energyOptimisationAssetId == null) {
      LOG.warning(
          String.format(
              "Unable to deploy Distro Energy for portfolio '%s'; asset '%s' has no parent '%s'",
              portfolio, assetId, EmsEnergyOptimisationAsset.class.getSimpleName()));
      return;
    }

    // find(..., EmsEnergyOptimisationAsset.class) returns null both for a missing asset and for one
    // of the wrong type, which are the same problem here: there is no net power forecast to submit.
    if (services
            .getAssetStorageService()
            .find(energyOptimisationAssetId, false, EmsEnergyOptimisationAsset.class)
        == null) {
      LOG.warning(
          String.format(
              "Unable to deploy Distro Energy for portfolio '%s'; parent '%s' of asset '%s' is not"
                  + " an existing '%s'",
              portfolio,
              energyOptimisationAssetId,
              assetId,
              EmsEnergyOptimisationAsset.class.getSimpleName()));
      return;
    }

    LOG.fine("Deploying Distro Energy for portfolio: " + portfolio);
    DistroEnergyHandler handler;
    try {
      handler =
          distroEnergyHandlerFactory.createHandler(
              assetId,
              new AttributeRef(
                  energyOptimisationAssetId, EmsEnergyOptimisationAsset.POWER_NET.getName()),
              portfolio,
              distroEnergyAsset.getClientKey().orElseThrow());
    } catch (Exception e) {
      // An invalid request interval or an unusable base URL must not take down the rest of the EMS
      // service.
      LOG.log(Level.SEVERE, "Failed to deploy Distro Energy for portfolio: " + portfolio, e);
      return;
    }
    // Registered before the schedule starts, so a handler whose deploy() is rejected during
    // shutdown is still reachable from stop() and gets its client closed.
    distroEnergyHandlerMap.put(assetId, handler);
    handler.deploy();
    LOG.fine("Deployed Distro Energy for portfolio: " + portfolio);
  }

  /**
   * Names of the credential attributes the asset leaves blank. Credentials live on the asset alone,
   * so each realm brings its own, and a handler is not started while one is missing.
   */
  private static List<String> missingCredentials(
      Asset<?> asset, List<AttributeDescriptor<String>> credentials) {
    return credentials.stream()
        .filter(
            descriptor ->
                asset.getAttributes().getValue(descriptor).filter(v -> !v.isBlank()).isEmpty())
        .map(AttributeDescriptor::getName)
        .toList();
  }

  private void stopDistroEnergyHandler(String assetId) {
    synchronized (distroEnergyLifecycleLock) {
      DistroEnergyHandler existing = distroEnergyHandlerMap.remove(assetId);
      if (existing != null) {
        existing.undeploy();
      }
    }
  }

  /**
   * Runs one Distro GOPACS order handler for the asset while {@code gopacsEnabled} is true and the
   * asset has a {@code gopacsPortfolio} and its own client credentials, and none otherwise. A
   * running handler with the same portfolio and credentials is left alone: its tracked orders are
   * restored from the asset on deploy, but a redeploy would still drop an in-flight poll.
   *
   * <p>A portfolio change stops the handler like a disable, canceling the open orders placed under
   * the old portfolio, and starts a new one. So does clearing a credential, since nothing could
   * track those orders afterwards. A credential change alone, such as a rotated secret, keeps the
   * orders: the new handler restores them from the asset, takes over the cancels still to retry,
   * and polls them with the new client.
   */
  private void reconcileDistroGopacsHandler(String assetId) {
    synchronized (distroGopacsLifecycleLock) {
      EmsDistroEnergyAsset asset = findSaved(assetId, EmsDistroEnergyAsset.class);
      if (asset == null) {
        return;
      }
      boolean enabled = asset.getGopacsEnabled().orElse(false);
      String portfolio = asset.getGopacsPortfolio().filter(p -> !p.isBlank()).orElse(null);
      DistroGopacsHandler.Credentials credentials = DistroGopacsHandler.Credentials.of(asset);
      List<String> missing =
          missingCredentials(
              asset,
              List.of(
                  EmsDistroEnergyAsset.GOPACS_CLIENT_ID,
                  EmsDistroEnergyAsset.GOPACS_CLIENT_SECRET));
      DistroGopacsHandler running = distroGopacsHandlerMap.get(assetId);
      DistroGopacsHandler replaced = null;
      boolean samePortfolio = running != null && running.getPortfolio().equals(portfolio);
      boolean upToDate =
          running == null
              ? !enabled
              : enabled && samePortfolio && running.getCredentials().equals(credentials);
      if (upToDate) {
        LOG.fine(
            String.format(
                "Distro GOPACS handler for asset %s already %s",
                assetId, enabled ? "running" : "stopped"));
        return;
      }
      if (running != null) {
        if (enabled && samePortfolio && missing.isEmpty()) {
          LOG.info(
              "Distro GOPACS credentials changed, restarting the handler and keeping its orders for"
                  + " asset: "
                  + assetId);
          distroGopacsHandlerMap.remove(assetId);
          running.undeploy(false);
          replaced = running;
        } else {
          LOG.info(
              String.format(
                  "%s, stopping Distro GOPACS handler for asset: %s",
                  !enabled
                      ? "gopacsEnabled is off"
                      : samePortfolio
                          ? "Distro GOPACS credentials cleared"
                          : "gopacsPortfolio changed",
                  assetId));
          stopDistroGopacsHandler(assetId);
          if (!enabled) {
            return;
          }
        }
      }
      if (portfolio == null) {
        LOG.warning(
            "gopacsEnabled is on but gopacsPortfolio is blank, not starting Distro GOPACS handler"
                + " for asset: "
                + assetId);
        return;
      }
      if (!missing.isEmpty()) {
        LOG.warning(
            String.format(
                "gopacsEnabled is on but asset %s has no %s, not starting Distro GOPACS handler",
                assetId, String.join(", ", missing)));
        return;
      }
      LOG.info(
          String.format(
              "gopacsEnabled is on, starting Distro GOPACS handler for asset %s, portfolio %s",
              assetId, portfolio));
      DistroGopacsHandler handler;
      try {
        handler = distroGopacsHandlerFactory.createHandler(assetId, portfolio, credentials);
      } catch (Exception e) {
        // An unusable URL must not take down the rest of the EMS service.
        LOG.log(Level.SEVERE, "Failed to deploy Distro GOPACS handler for asset: " + assetId, e);
        return;
      }
      if (replaced != null) {
        handler.takeOverCancelRequests(replaced);
      }
      // Registered before deploy() for the same reason as the day-ahead handler.
      distroGopacsHandlerMap.put(assetId, handler);
      handler.deploy();
    }
  }

  /**
   * Stops the handler for good and cancels its open orders, so none can still be matched at Distro
   * once nothing tracks them.
   */
  private void stopDistroGopacsHandler(String assetId) {
    synchronized (distroGopacsLifecycleLock) {
      DistroGopacsHandler existing = distroGopacsHandlerMap.remove(assetId);
      if (existing != null) {
        existing.undeploy(true);
      }
    }
  }

  protected void processAssetChange(PersistenceEvent<?> persistenceEvent) {
    if (persistenceEvent.getEntity()
        instanceof EmsEnergyOptimisationAsset emsEnergyOptimisationAsset) {
      if (persistenceEvent.getCause() == PersistenceEvent.Cause.DELETE) {
        stopOptimisation(emsEnergyOptimisationAsset.getId());
      }
    } else if (persistenceEvent.getEntity() instanceof EmsGOPACSAsset emsGOPACSAsset) {
      switch (persistenceEvent.getCause()) {
        // Stopping goes by asset id because the entity carries the EAN as saved, which is not
        // necessarily the key the running handler was registered under.
        case DELETE -> stopGopacsAsset(emsGOPACSAsset.getId());
        case CREATE, UPDATE -> {
          reconcileGopacsAsset(emsGOPACSAsset.getId());
          syncDistroGopacsInputsFrom(emsGOPACSAsset);
        }
      }
    } else if (persistenceEvent.getEntity() instanceof EmsDistroEnergyAsset emsDistroEnergyAsset) {
      // distroEnergyHandlerMap is keyed by asset id, not portfolio: stop by asset id so this
      // actually finds the handler to remove, and so DELETE cleans up even if the portfolio
      // attribute is absent on the entity snapshot.
      String assetId = emsDistroEnergyAsset.getId();
      switch (persistenceEvent.getCause()) {
        case DELETE -> {
          stopDistroEnergyHandler(assetId);
          stopDistroGopacsHandler(assetId);
        }
        case CREATE, UPDATE -> {
          reconcileDistroGopacsHandler(assetId);
          // Also covers the Distro asset being created after, or moved next to, its GOPACS
          // sibling.
          syncDistroGopacsInputsTo(emsDistroEnergyAsset);
          reconcileDistroEnergyHandler(assetId);
        }
        // DELETE_FINISHED is the physical removal of an asset DELETE already stopped.
        default -> {}
      }
    }
  }

  private void processAttributeEvent(AttributeEvent attributeEvent) {
    String assetType = attributeEvent.getAssetType();

    if (assetType.equals(EmsEnergyOptimisationAsset.DESCRIPTOR.getName())) {
      processAttributeEventEmsEnergyOptimisationAsset(attributeEvent);
      return;
    }

    if (assetType.equals(EmsGOPACSAsset.DESCRIPTOR.getName())) {
      processAttributeEventEmsGOPACSAsset(attributeEvent);
      return;
    }

    if (assetType.equals(EmsDistroEnergyAsset.DESCRIPTOR.getName())) {
      processAttributeEventEmsDistroEnergyAsset(attributeEvent);
    }
  }

  private void processAttributeEventEmsEnergyOptimisationAsset(AttributeEvent attributeEvent) {
    String assetId = attributeEvent.getId();

    // Get asset from database
    EmsEnergyOptimisationAsset energyOptimisationAsset =
        (EmsEnergyOptimisationAsset) services.getAssetStorageService().find(assetId);

    // Check if asset exists
    if (energyOptimisationAsset == null) {
      return;
    }

    String logPrefix =
        String.format(
            "assetType='%s', assetId='%s', assetName='%s', attributeName='%s'",
            attributeEvent.getAssetType(),
            attributeEvent.getId(),
            attributeEvent.getAssetName(),
            attributeEvent.getName());
    String attributeName = attributeEvent.getName();

    // Disable/enable optimization service
    if (attributeName.equals(EmsEnergyOptimisationAsset.DISABLE_OPTIMISATION_SERVICE.getName())) {
      boolean disabled = (Boolean) attributeEvent.getValue().orElse(false);

      if (!disabled && !energyOptimisationAssetsMap.containsKey(assetId)) {
        if (services.getGatewayService().getLocallyRegisteredGatewayId(assetId, null) == null) {
          LOG.info(String.format("%s; Enabled energy optimization service", logPrefix));
          startOptimisation(assetId);
        }
      } else if (disabled && energyOptimisationAssetsMap.containsKey(assetId)) {
        stopOptimisation(assetId);
        LOG.info(String.format("%s; Disabled energy optimization service", logPrefix));
      }
      return;
    }

    // Generate power maximum profile manual input
    if (attributeName.equals(
        EmsEnergyOptimisationAsset.GENERATE_POWER_LIMIT_MAXIMUM_PROFILE_MANUAL_INPUT.getName())) {
      boolean generatePowerLimitMaximumProfileManualInput =
          (Boolean) attributeEvent.getValue().orElse(false);

      if (!generatePowerLimitMaximumProfileManualInput) {
        return;
      }

      // Add 1-second delay before resetting checkbox for user-friendliness
      services
          .getScheduledExecutorService()
          .schedule(
              () ->
                  services
                      .getAssetProcessingService()
                      .sendAttributeEvent(
                          new AttributeEvent(assetId, attributeName, false),
                          getClass().getSimpleName()),
              1,
              TimeUnit.SECONDS);

      Double powerLimitMaximumInput =
          energyOptimisationAsset.getPowerLimitMaximumInput().orElse(null);

      if (powerLimitMaximumInput == null) {
        LOG.warning(
            String.format(
                "%s; '%s' attribute value is missing. Unable to generate power limit maximum profile",
                logPrefix, EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_INPUT.getName()));
        return;
      }

      String powerLimitMaximumProfileManualInput =
          energyOptimisationAsset.getPowerLimitMaximumProfileManualInput().orElse("");

      if (!powerLimitMaximumProfileManualInput.isBlank()) {
        LOG.warning(
            String.format(
                "%s; '%s' attribute is already set. Remove current power limit maximum profile to generate a new power limit profile",
                logPrefix,
                EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL_INPUT.getName()));
        return;
      }

      String powerLimitMaximumProfileCsv = generatePowerLimitProfile(powerLimitMaximumInput);
      services
          .getAssetProcessingService()
          .sendAttributeEvent(
              new AttributeEvent(
                  energyOptimisationAsset.getId(),
                  EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL_INPUT,
                  powerLimitMaximumProfileCsv),
              getClass().getSimpleName());
    }

    // Generate power limit minimum profile input
    if (attributeName.equals(
        EmsEnergyOptimisationAsset.GENERATE_POWER_LIMIT_MINIMUM_PROFILE_MANUAL_INPUT.getName())) {
      boolean generatePowerLimitMinimumProfileManualInput =
          (Boolean) attributeEvent.getValue().orElse(false);

      if (!generatePowerLimitMinimumProfileManualInput) {
        return;
      }

      // Add 1-second delay before resetting checkbox for user-friendliness
      services
          .getScheduledExecutorService()
          .schedule(
              () ->
                  services
                      .getAssetProcessingService()
                      .sendAttributeEvent(
                          new AttributeEvent(assetId, attributeName, false),
                          getClass().getSimpleName()),
              1,
              TimeUnit.SECONDS);

      Double powerLimitMinimumInput =
          energyOptimisationAsset.getPowerLimitMinimumInput().orElse(null);

      if (powerLimitMinimumInput == null) {
        LOG.warning(
            String.format(
                "%s; '%s' attribute value is missing. Unable to generate power limit minimum profile",
                logPrefix, EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_INPUT.getName()));
        return;
      }

      String powerLimitMinimumProfileManualInput =
          energyOptimisationAsset.getPowerLimitMinimumProfileManualInput().orElse("");

      if (!powerLimitMinimumProfileManualInput.isBlank()) {
        LOG.warning(
            String.format(
                "%s; '%s' attribute is already set. Remove current power limit minimum profile to generate a new power limit profile",
                logPrefix,
                EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL_INPUT.getName()));
        return;
      }

      String powerLimitMinimumProfileCsv = generatePowerLimitProfile(powerLimitMinimumInput);
      services
          .getAssetProcessingService()
          .sendAttributeEvent(
              new AttributeEvent(
                  energyOptimisationAsset.getId(),
                  EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL_INPUT,
                  powerLimitMinimumProfileCsv),
              getClass().getSimpleName());
    }

    // Update power limit maximum profile manual
    if (attributeName.equals(
        EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL_INPUT.getName())) {
      if (!energyOptimisationAssetsMap.containsKey(assetId)) {
        LOG.warning(
            String.format(
                "%s; Optimization is disabled. The manual power limit profile has been updated but has not been loaded into the forecast database.",
                logPrefix));
        return;
      }

      String powerLimitMaximumProfileManualInput = (String) attributeEvent.getValue().orElse("");

      if (powerLimitMaximumProfileManualInput.isBlank()) {
        return;
      }

      // Parse CSV
      List<String[]> parsedCSV = parseCSV(powerLimitMaximumProfileManualInput, ",", logPrefix);

      // Convert parsed CSV to database insertable data-points
      List<ValueDatapoint<?>> powerLimitMaximumProfileManual =
          csvToValueDatapoints(parsedCSV, logPrefix);
      services
          .getAssetPredictedDatapointService()
          .updateValues(
              assetId,
              EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL.getName(),
              powerLimitMaximumProfileManual);

      List<List<ValueDatapoint<?>>> powerLimitProfiles = new ArrayList<>();
      powerLimitProfiles.add(powerLimitMaximumProfileManual);

      EmsGOPACSAsset gopacsAsset = getGopacsAsset(energyOptimisationAsset);

      if (gopacsAsset != null) {
        // Forecast data-point range of 1 week
        long startTimeMillis = services.getTimerService().getCurrentTimeMillis();
        long endTimeMillis =
            startTimeMillis - startTimeMillis % (24 * 60 * 60000) + (8 * 24 * 60 * 60000);
        AssetDatapointAllQuery assetDatapointQuery =
            new AssetDatapointAllQuery(startTimeMillis, endTimeMillis);

        // Get power limit profile day-ahead
        List<ValueDatapoint<?>> powerLimitMaximumProfileDayAhead =
            services
                .getAssetPredictedDatapointService()
                .queryDatapoints(
                    gopacsAsset.getId(),
                    EmsGOPACSAsset.POWER_LIMIT_MAXIMUM_PROFILE_FLEX_ORDER.getName(),
                    assetDatapointQuery);
        powerLimitProfiles.add(powerLimitMaximumProfileDayAhead);
      }

      // Update power limit maximum profile total
      List<ValueDatapoint<?>> powerLimitMaximumProfileTotal =
          calculatePowerLimitProfileTotal(powerLimitProfiles, "floor");
      services
          .getAssetPredictedDatapointService()
          .updateValues(
              assetId,
              EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_TOTAL.getName(),
              powerLimitMaximumProfileTotal);
    }

    // Update power limit minimum profile manual
    if (attributeName.equals(
        EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL_INPUT.getName())) {
      if (!energyOptimisationAssetsMap.containsKey(assetId)) {
        LOG.warning(
            String.format(
                "%s; Optimization is disabled. The manual power limit profile has been updated but has not been loaded into the forecast database.",
                logPrefix));
        return;
      }

      String powerLimitMinimumProfileManualInput = (String) attributeEvent.getValue().orElse("");

      if (powerLimitMinimumProfileManualInput.isBlank()) {
        return;
      }

      // Parse CSV
      List<String[]> parsedCSV = parseCSV(powerLimitMinimumProfileManualInput, ",", logPrefix);

      // Convert parsed CSV to database insertable data-points
      List<ValueDatapoint<?>> powerLimitMinimumProfileManual =
          csvToValueDatapoints(parsedCSV, logPrefix);
      services
          .getAssetPredictedDatapointService()
          .updateValues(
              assetId,
              EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL.getName(),
              powerLimitMinimumProfileManual);

      List<List<ValueDatapoint<?>>> powerLimitProfiles = new ArrayList<>();
      powerLimitProfiles.add(powerLimitMinimumProfileManual);

      EmsGOPACSAsset gopacsAsset = getGopacsAsset(energyOptimisationAsset);

      if (gopacsAsset != null) {
        // Forecast data-point range of 1 week
        long startTimeMillis = services.getTimerService().getCurrentTimeMillis();
        long endTimeMillis =
            startTimeMillis - startTimeMillis % (24 * 60 * 60000) + (8 * 24 * 60 * 60000);
        AssetDatapointAllQuery assetDatapointQuery =
            new AssetDatapointAllQuery(startTimeMillis, endTimeMillis);

        // Get power limit profile day-ahead
        List<ValueDatapoint<?>> powerLimitMinimumProfileDayAhead =
            services
                .getAssetPredictedDatapointService()
                .queryDatapoints(
                    gopacsAsset.getId(),
                    EmsGOPACSAsset.POWER_LIMIT_MINIMUM_PROFILE_FLEX_ORDER.getName(),
                    assetDatapointQuery);
        powerLimitProfiles.add(powerLimitMinimumProfileDayAhead);
      }

      // Update power limit minimum profile total
      List<ValueDatapoint<?>> powerLimitMinimumProfileTotal =
          calculatePowerLimitProfileTotal(powerLimitProfiles, "ceil");
      services
          .getAssetPredictedDatapointService()
          .updateValues(
              assetId,
              EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_TOTAL.getName(),
              powerLimitMinimumProfileTotal);
    }

    // Run selected optimization method
    if (attributeName.equals(EmsEnergyOptimisationAsset.OPTIMISATION_METHOD.getName())) {
      if (energyOptimisationAssetsMap.containsKey(assetId)) {
        // Reset advanced settings attributes field
        services
            .getAssetProcessingService()
            .sendAttributeEvent(
                new AttributeEvent(
                    energyOptimisationAsset.getId(),
                    EmsEnergyOptimisationAsset.ADVANCED_SETTINGS_ATTRIBUTES,
                    null),
                getClass().getSimpleName());

        String optimisationMethodName =
            attributeEvent
                .getValue()
                .orElse(EmsEnergyOptimisationAsset.OptimisationMethodValueType.None)
                .toString();
        OptimisationMethodsLoader optimisationMethodsLoader = new OptimisationMethodsLoader();
        services
            .getScheduledExecutorService()
            .schedule(
                () ->
                    optimisationMethodsLoader.runOptimisationMethod(
                        optimisationMethodName, assetId, services),
                1,
                TimeUnit.SECONDS);
      }
    }
  }

  private void processAttributeEventEmsGOPACSAsset(AttributeEvent attributeEvent) {
    String assetId = attributeEvent.getId();

    // Get asset from database
    EmsGOPACSAsset gopacsAsset = (EmsGOPACSAsset) services.getAssetStorageService().find(assetId);

    // Check if asset exists
    if (gopacsAsset == null) {
      return;
    }

    String attributeName = attributeEvent.getName();

    // A save reaches this service as a persistence event and again as the attribute events
    // AssetStorageService raises from it, and a save that touches anything besides the attributes
    // republishes every attribute whether it changed or not. Both paths run the same reconcile, so
    // whichever arrives second finds the handler already in its target state and leaves it alone.
    if (GOPACS_LIFECYCLE_ATTRIBUTES.contains(attributeName)) {
      reconcileGopacsAsset(assetId);
    }

    if (GOPACS_TO_DISTRO_INPUTS.keySet().stream()
        .anyMatch(source -> source.getName().equals(attributeName))) {
      syncDistroGopacsInputsFrom(gopacsAsset);
    }

    // Handle bid confirmation
    if (attributeName.equals(EmsGOPACSAsset.REDISPATCH_CONFIRM_BID.getName())) {
      boolean confirmed = (Boolean) attributeEvent.getValue().orElse(false);
      if (confirmed) {
        gopacsAsset
            .getContractedEan()
            .ifPresent(
                contractedEan -> {
                  GOPACSRedispatchHandler handler = gopacsRedispatchHandlerMap.get(contractedEan);
                  if (handler != null) {
                    handler.handleConfirmation();
                  } else {
                    LOG.warning(
                        "No redispatch handler running for EAN '"
                            + contractedEan
                            + "' while processing bid confirmation for asset '"
                            + gopacsAsset.getId()
                            + "'");
                    services
                        .getAssetProcessingService()
                        .sendAttributeEvent(
                            new AttributeEvent(
                                gopacsAsset.getId(),
                                EmsGOPACSAsset.REDISPATCH_CONFIRM_BID.getName(),
                                false),
                            getClass().getSimpleName());
                  }
                });
      }
    }
  }

  private void processAttributeEventEmsDistroEnergyAsset(AttributeEvent attributeEvent) {
    String assetId = attributeEvent.getId();

    // Get asset from database
    EmsDistroEnergyAsset emsDistroEnergyAsset =
        (EmsDistroEnergyAsset) services.getAssetStorageService().find(assetId);

    // Check if asset exists
    if (emsDistroEnergyAsset == null) {
      return;
    }

    String attributeName = attributeEvent.getName();

    // Restarted rather than updated in place: the handler holds both for its lifetime, and the
    // start validates them again.
    if (attributeName.equals(EmsDistroEnergyAsset.PORTFOLIO.getName())
        || attributeName.equals(EmsDistroEnergyAsset.CLIENT_KEY.getName())) {
      reconcileDistroEnergyHandler(assetId);
    }

    // The GOPACS order handler only runs under a gopacsPortfolio and its own credentials, so a
    // write to any of them has to start, restart or stop the handler like toggling gopacsEnabled.
    if (attributeName.equals(EmsDistroEnergyAsset.GOPACS_ENABLED.getName())
        || attributeName.equals(EmsDistroEnergyAsset.GOPACS_PORTFOLIO.getName())
        || attributeName.equals(EmsDistroEnergyAsset.GOPACS_CLIENT_ID.getName())
        || attributeName.equals(EmsDistroEnergyAsset.GOPACS_CLIENT_SECRET.getName())) {
      reconcileDistroGopacsHandler(assetId);
    } else if (DistroGopacsHandler.INPUTS.contains(attributeName)) {
      DistroGopacsHandler handler = distroGopacsHandlerMap.get(assetId);
      if (handler != null) {
        handler.onAttributeEvent(attributeEvent);
      } else if (attributeEvent.getValue().filter(Boolean.TRUE::equals).isPresent()) {
        // Only the operator flags: announcement inputs are copied in whether a handler runs or not.
        LOG.warning(
            String.format(
                "Ignoring %s for asset %s: no Distro GOPACS handler is running. Check that"
                    + " gopacsEnabled is on and that gopacsPortfolio, gopacsClientId and"
                    + " gopacsClientSecret are set",
                attributeName, assetId));
      }
    }
  }

  private void updatePowerLimitProfileManualForecasts(
      EmsEnergyOptimisationAsset energyOptimisationAsset) {
    String logPrefix =
        String.format(
            "assetType='%s', assetId='%s', assetName='%s'",
            energyOptimisationAsset.getAssetType(),
            energyOptimisationAsset.getId(),
            energyOptimisationAsset.getAssetName());
    String[] powerLimitTypes = {"maximum", "minimum"};

    for (String powerLimitType : powerLimitTypes) {
      String powerLimitProfileManualInput;
      String powerLimitProfileManualAttributeName;

      if (powerLimitType.equals("maximum")) {
        powerLimitProfileManualInput =
            energyOptimisationAsset.getPowerLimitMaximumProfileManualInput().orElse("");
        powerLimitProfileManualAttributeName =
            EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL.getName();
      } else {
        powerLimitProfileManualInput =
            energyOptimisationAsset.getPowerLimitMinimumProfileManualInput().orElse("");
        powerLimitProfileManualAttributeName =
            EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL.getName();
      }

      if (powerLimitProfileManualInput.isBlank()) {
        continue;
      }

      // Parse CSV
      List<String[]> parsedCSV = parseCSV(powerLimitProfileManualInput, ",", logPrefix);

      // Convert parsed CSV to database insertable data-points
      List<ValueDatapoint<?>> powerLimitProfileManual = csvToValueDatapoints(parsedCSV, logPrefix);

      // Update manual forecast
      services
          .getAssetPredictedDatapointService()
          .updateValues(
              energyOptimisationAsset.getId(),
              powerLimitProfileManualAttributeName,
              powerLimitProfileManual);
    }
  }

  private void updatePowerLimitProfileAttributes(Asset<?> asset, String[] attributeNames) {
    String assetId = asset.getId();

    // Get forecast data-points for current 15 minute interval
    long currentTimeMillis = services.getTimerService().getCurrentTimeMillis();
    long startTimeMillis = currentTimeMillis - currentTimeMillis % (15 * 60000);
    long endTimeMillis = startTimeMillis + (15 * 60000);
    AssetDatapointAllQuery assetDatapointQuery =
        new AssetDatapointAllQuery(startTimeMillis, endTimeMillis);

    for (String attributeName : attributeNames) {
      List<ValueDatapoint<?>> forecastDatapoints =
          services
              .getAssetPredictedDatapointService()
              .queryDatapoints(assetId, attributeName, assetDatapointQuery);

      // Check if there are forecast data-points in the database
      if (forecastDatapoints.isEmpty()) {
        continue;
      }

      // The last data-point in list is the first data-point in the 15-minute interval
      ValueDatapoint<?> forecastDatapoint = forecastDatapoints.getLast();
      long forecastAttributeMillis =
          asset.getAttributes().get(attributeName).flatMap(Attribute::getTimestamp).orElse(0L);

      // Update attribute with new forecast value
      if (forecastDatapoint.getTimestamp() > forecastAttributeMillis
          && forecastDatapoint.getTimestamp() <= currentTimeMillis) {
        Double powerLimit = (Double) forecastDatapoint.getValue();
        long timestampMillis = forecastDatapoint.getTimestamp();
        services
            .getAssetProcessingService()
            .sendAttributeEvent(
                new AttributeEvent(assetId, attributeName, powerLimit, timestampMillis));
      }
    }
  }

  private void updatePowerLimitProfileTotalForecasts(
      EmsEnergyOptimisationAsset energyOptimisationAsset, EmsGOPACSAsset gopacsAsset) {
    String energyOptimisationAssetId = energyOptimisationAsset.getId();

    // Forecast data-point range of 1 week
    long startTimeMillis = services.getTimerService().getCurrentTimeMillis();
    long endTimeMillis =
        startTimeMillis - startTimeMillis % (24 * 60 * 60000) + (8 * 24 * 60 * 60000);
    AssetDatapointAllQuery assetDatapointQuery =
        new AssetDatapointAllQuery(startTimeMillis, endTimeMillis);

    // Get power limit profiles
    List<ValueDatapoint<?>> powerLimitMaximumProfileManual =
        services
            .getAssetPredictedDatapointService()
            .queryDatapoints(
                energyOptimisationAssetId,
                EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_MANUAL.getName(),
                assetDatapointQuery);
    List<ValueDatapoint<?>> powerLimitMinimumProfileManual =
        services
            .getAssetPredictedDatapointService()
            .queryDatapoints(
                energyOptimisationAssetId,
                EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_MANUAL.getName(),
                assetDatapointQuery);

    List<ValueDatapoint<?>> powerLimitMaximumProfileTotal;
    List<ValueDatapoint<?>> powerLimitMinimumProfileTotal;

    if (gopacsAsset != null) {
      List<ValueDatapoint<?>> powerLimitMaximumProfileDayAhead =
          services
              .getAssetPredictedDatapointService()
              .queryDatapoints(
                  gopacsAsset.getId(),
                  EmsGOPACSAsset.POWER_LIMIT_MAXIMUM_PROFILE_FLEX_ORDER.getName(),
                  assetDatapointQuery);
      List<ValueDatapoint<?>> powerLimitMinimumProfileDayAhead =
          services
              .getAssetPredictedDatapointService()
              .queryDatapoints(
                  gopacsAsset.getId(),
                  EmsGOPACSAsset.POWER_LIMIT_MINIMUM_PROFILE_FLEX_ORDER.getName(),
                  assetDatapointQuery);

      // Calculate power limit profile totals
      List<List<ValueDatapoint<?>>> powerLimitMaximumProfiles = new ArrayList<>();
      powerLimitMaximumProfiles.add(powerLimitMaximumProfileDayAhead);
      powerLimitMaximumProfiles.add(powerLimitMaximumProfileManual);

      List<List<ValueDatapoint<?>>> powerLimitMinimumProfiles = new ArrayList<>();
      powerLimitMinimumProfiles.add(powerLimitMinimumProfileDayAhead);
      powerLimitMinimumProfiles.add(powerLimitMinimumProfileManual);

      powerLimitMaximumProfileTotal =
          calculatePowerLimitProfileTotal(powerLimitMaximumProfiles, "floor");
      powerLimitMinimumProfileTotal =
          calculatePowerLimitProfileTotal(powerLimitMinimumProfiles, "ceil");
    } else {
      powerLimitMaximumProfileTotal = powerLimitMaximumProfileManual;
      powerLimitMinimumProfileTotal = powerLimitMinimumProfileManual;
    }

    // Update power limit profile totals
    services
        .getAssetPredictedDatapointService()
        .updateValues(
            energyOptimisationAssetId,
            EmsEnergyOptimisationAsset.POWER_LIMIT_MAXIMUM_PROFILE_TOTAL.getName(),
            powerLimitMaximumProfileTotal);
    services
        .getAssetPredictedDatapointService()
        .updateValues(
            energyOptimisationAssetId,
            EmsEnergyOptimisationAsset.POWER_LIMIT_MINIMUM_PROFILE_TOTAL.getName(),
            powerLimitMinimumProfileTotal);
  }

  private EmsGOPACSAsset getGopacsAsset(EmsEnergyOptimisationAsset energyOptimisationAsset) {
    String logPrefix =
        String.format(
            "assetType='%s', assetId='%s', assetName='%s'",
            energyOptimisationAsset.getAssetType(),
            energyOptimisationAsset.getId(),
            energyOptimisationAsset.getAssetName());
    return getGopacsAsset(energyOptimisationAsset.getId(), logPrefix);
  }

  /** The one GOPACS asset under the parent, or null if there is none or more than one. */
  private EmsGOPACSAsset getGopacsAsset(String parentId, String logPrefix) {
    EmsGOPACSAsset gopacsAsset = null;

    // Check for GOPACS assets
    List<EmsGOPACSAsset> gopacsAssets =
        services
            .getAssetStorageService()
            .findAll(new AssetQuery().parents(parentId).types(EmsGOPACSAsset.class))
            .stream()
            .map(asset -> (EmsGOPACSAsset) asset)
            .toList();

    if (gopacsAssets.size() == 1) {
      gopacsAsset = gopacsAssets.getFirst();
    } else if (gopacsAssets.size() > 1) {
      LOG.warning(
          String.format(
              "%s; Found %s '%s' assets; Only 1 '%s' asset is allowed; Remove additional '%s' assets",
              logPrefix,
              gopacsAssets.size(),
              EmsGOPACSAsset.class.getSimpleName(),
              EmsGOPACSAsset.class.getSimpleName(),
              EmsGOPACSAsset.class.getSimpleName()));
    }

    return gopacsAsset;
  }

  /**
   * Copies the announcement inputs from the GOPACS asset to every Distro asset next to it. Goes
   * through {@link #syncDistroGopacsInputsTo}, so nothing is copied while the parent has more than
   * one GOPACS asset.
   */
  private void syncDistroGopacsInputsFrom(EmsGOPACSAsset gopacsAsset) {
    if (gopacsAsset.getParentId() == null) {
      return;
    }
    services
        .getAssetStorageService()
        .findAll(
            new AssetQuery().parents(gopacsAsset.getParentId()).types(EmsDistroEnergyAsset.class))
        .forEach(asset -> syncDistroGopacsInputsTo((EmsDistroEnergyAsset) asset));
  }

  /** Copies the announcement inputs to the Distro asset from the GOPACS asset next to it. */
  private void syncDistroGopacsInputsTo(EmsDistroEnergyAsset distroEnergyAsset) {
    if (distroEnergyAsset.getParentId() == null) {
      return;
    }
    String logPrefix =
        String.format(
            "assetType='%s', assetId='%s', assetName='%s'",
            distroEnergyAsset.getType(), distroEnergyAsset.getId(), distroEnergyAsset.getName());
    EmsGOPACSAsset gopacsAsset = getGopacsAsset(distroEnergyAsset.getParentId(), logPrefix);
    if (gopacsAsset != null) {
      syncDistroGopacsInputs(gopacsAsset, distroEnergyAsset);
    }
  }

  /**
   * Writes every announcement input whose value differs from the GOPACS asset's. Unchanged ones are
   * skipped, so the redispatch poller rewriting the same announcement on each poll does not rewrite
   * the Distro asset too.
   */
  private void syncDistroGopacsInputs(
      EmsGOPACSAsset gopacsAsset, EmsDistroEnergyAsset distroEnergyAsset) {
    GOPACS_TO_DISTRO_INPUTS.forEach(
        (source, target) -> {
          Optional<Attribute<Object>> targetAttribute =
              distroEnergyAsset.getAttribute(target.getName());
          if (targetAttribute.isEmpty()) {
            LOG.fine(
                String.format(
                    "Distro asset %s has no %s attribute, not copying %s from GOPACS asset %s",
                    distroEnergyAsset.getId(),
                    target.getName(),
                    source.getName(),
                    gopacsAsset.getId()));
            return;
          }
          Object value =
              gopacsAsset.getAttribute(source.getName()).flatMap(Attribute::getValue).orElse(null);
          if (Objects.equals(value, targetAttribute.get().getValue().orElse(null))) {
            return;
          }
          services
              .getAssetProcessingService()
              .sendAttributeEvent(
                  new AttributeEvent(distroEnergyAsset.getId(), target.getName(), value),
                  getClass().getSimpleName());
        });
  }

  private String generatePowerLimitProfile(double powerLimit) {
    LocalDateTime startOfDay = LocalDateTime.now().toLocalDate().atStartOfDay();
    LocalDateTime endOfDay = startOfDay.plusDays(1);

    List<String> dailyIntervals = new ArrayList<>();

    // Generate 15-minute intervals for a day
    for (LocalDateTime dateTime = startOfDay;
        dateTime.isBefore(endOfDay);
        dateTime = dateTime.plusMinutes(15)) {
      String time = dateTime.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"));
      dailyIntervals.add(time);
    }

    String[] days = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    StringBuilder powerLimitProfileCsv = new StringBuilder();

    // Generate power limit profile for a week
    for (String day : days) {
      for (String time : dailyIntervals) {
        String powerLimitProfileEntry = String.format("%s %s,%s\n", day, time, powerLimit);
        powerLimitProfileCsv.append(powerLimitProfileEntry);
      }
    }

    return powerLimitProfileCsv.toString();
  }

  private List<String[]> parseCSV(String csvFile, String delimiter, String logPrefix) {
    List<String[]> data = new ArrayList<>();

    BufferedReader reader = null;

    try {
      reader = new BufferedReader(new StringReader(csvFile));
      String line;
      while ((line = reader.readLine()) != null) {
        // Split data based on delimiter
        String[] row = line.split(delimiter + "(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);

        // Handle escape character "double quotes"
        for (int i = 0; i < row.length; i++) {
          row[i] = row[i].replaceFirst("\"", "");

          if (row[i].endsWith("\"")) {
            row[i] = row[i].substring(0, row[i].length() - 1);
          }
          row[i] = row[i].replace("\"\"", "\"");
        }

        data.add(row);
      }
    } catch (IOException e) {
      LOG.warning(String.format("%s; Error while parsing CSV file; Exception: %s", logPrefix, e));
    } finally {
      try {
        assert reader != null;
        reader.close();
      } catch (IOException e) {
        LOG.warning(
            String.format("%s; Error while closing CSV file reader; Exception: %s", logPrefix, e));
      }
    }

    return data;
  }

  private List<ValueDatapoint<?>> csvToValueDatapoints(List<String[]> parsedCSV, String logPrefix) {
    List<ValueDatapoint<?>> valueDatapointList = new ArrayList<>();

    // Get dates for the coming 7 days starting from today
    Map<String, String> dayToDateMap = weekDates();

    List<String> incorrectlyFormattedRows = new ArrayList<>();
    SimpleDateFormat simpleDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm");
    DateTimeFormatter dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    long currentMillis = System.currentTimeMillis();

    for (String[] line : parsedCSV) {
      int rowLength = line.length;

      if (rowLength != 2) {
        incorrectlyFormattedRows.add(Arrays.toString(line));
        continue;
      }

      String dayTimeStr = line[0];
      String valueStr = line[1];

      String dayAbbreviation = dayTimeStr.split(" ")[0];
      String dateStr = dayToDateMap.get(dayAbbreviation);
      LocalDate today = LocalDate.now();

      if (dateStr != null) {
        // Replace the day in the input string with the date
        String dateTimeStr = dayTimeStr.replaceFirst(dayAbbreviation, dateStr);

        try {
          LocalDate timestampLocalDate = LocalDate.parse(dateTimeStr, dateTimeFormatter);
          long timestampMillis = simpleDateFormat.parse(dateTimeStr).getTime();
          double value = Double.parseDouble(valueStr);

          // Add this day next week
          if (today.equals(timestampLocalDate)) {
            long timestampMillisPlusOneWeek = timestampMillis + 604800000L;
            valueDatapointList.add((new ValueDatapoint<>(timestampMillisPlusOneWeek, value)));
          }

          if (timestampMillis > currentMillis) {
            valueDatapointList.add((new ValueDatapoint<>(timestampMillis, value)));
          }
        } catch (Exception e) {
          incorrectlyFormattedRows.add(Arrays.toString(line));
        }

      } else {
        incorrectlyFormattedRows.add(Arrays.toString(line));
      }
    }

    if (incorrectlyFormattedRows.size() > 0) {
      LOG.warning(
          String.format(
              "%s; Input is incorrectly formatted at row %s;",
              logPrefix, incorrectlyFormattedRows));
    }

    return valueDatapointList;
  }

  private Map<String, String> weekDates() {
    String[] dayAbbreviations = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    // Map to match day abbreviations with DayOfWeek enum
    Map<String, DayOfWeek> dayMap = new HashMap<>();
    dayMap.put("Mon", DayOfWeek.MONDAY);
    dayMap.put("Tue", DayOfWeek.TUESDAY);
    dayMap.put("Wed", DayOfWeek.WEDNESDAY);
    dayMap.put("Thu", DayOfWeek.THURSDAY);
    dayMap.put("Fri", DayOfWeek.FRIDAY);
    dayMap.put("Sat", DayOfWeek.SATURDAY);
    dayMap.put("Sun", DayOfWeek.SUNDAY);

    LocalDate today = LocalDate.now();
    Map<String, String> dayToDateMap = new HashMap<>();
    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    for (String dayAbbreviation : dayAbbreviations) {
      // Get day of week for the day abbreviation
      DayOfWeek dayOfWeek = dayMap.get(dayAbbreviation);

      // Get date of day of week for this week
      LocalDate date = today.with(dayOfWeek);

      // If the day is in the past for this week, add 7 days to move to next week
      if (date.isBefore(today)) {
        date = date.plusWeeks(1);
      }

      dayToDateMap.put(dayAbbreviation, date.format(formatter));
    }

    return dayToDateMap;
  }

  private List<ValueDatapoint<?>> calculatePowerLimitProfileTotal(
      List<List<ValueDatapoint<?>>> powerLimitProfiles, String floorOrCeil) {
    List<ValueDatapoint<?>> powerLimitProfileTotal = new ArrayList<>();
    Map<Long, List<Double>> mergedMap = new HashMap<>();

    for (List<ValueDatapoint<?>> powerLimitProfile : powerLimitProfiles) {
      for (ValueDatapoint<?> valueDatapoint : powerLimitProfile) {
        long timestamp = valueDatapoint.getTimestamp();
        Double value = (Double) valueDatapoint.getValue();
        mergedMap.computeIfAbsent(timestamp, k -> new ArrayList<>()).add(value);
      }
    }

    if (floorOrCeil.equals("floor")) {
      mergedMap.forEach(
          (timestamp, values) -> {
            ValueDatapoint<?> valueDatapoint =
                new ValueDatapoint<>(timestamp, Collections.min(values));
            powerLimitProfileTotal.add(valueDatapoint);
          });
    } else if (floorOrCeil.equals("ceil")) {
      mergedMap.forEach(
          (timestamp, values) -> {
            ValueDatapoint<?> valueDatapoint =
                new ValueDatapoint<>(timestamp, Collections.max(values));
            powerLimitProfileTotal.add(valueDatapoint);
          });
    }

    return powerLimitProfileTotal;
  }
}
