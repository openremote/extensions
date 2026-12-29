/*
 * Copyright 2026, OpenRemote Inc.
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
package org.openremote.extension.ems.manager

import org.apache.camel.impl.DefaultCamelContext
import org.openremote.container.message.MessageBrokerService
import org.openremote.container.timer.TimerService
import org.openremote.extension.ems.agent.EmsDistroEnergyAsset
import org.openremote.extension.ems.agent.EmsEnergyOptimisationAsset
import org.openremote.extension.ems.manager.distroenergy.DistroEnergyHandler
import org.openremote.extension.ems.manager.distroenergy.DistroGopacsHandler
import org.openremote.extension.ems.manager.distroenergy.DistroGopacsResource
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetPredictedDatapointService
import org.openremote.manager.event.ClientEventService
import org.openremote.model.Container
import org.openremote.model.PersistenceEvent
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.attribute.AttributeRef
import org.openremote.model.query.AssetQuery
import org.openremote.model.util.ValueUtil
import spock.lang.Specification

import java.util.concurrent.ScheduledExecutorService

/**
 * Exercises {@link EmsOptimisationService#processAssetChange} for {@link EmsDistroEnergyAsset}
 * persistence events, via a recording {@code DistroEnergyHandler} subclass -- the same pattern
 * {@code GOPACSHandlerTest} uses for {@code GOPACSHandler} -- rather than mocking the class.
 * {@code DistroEnergyHandler} builds a real {@code ResteasyClient} from its {@code Container} in
 * the constructor, so the fake {@code Container} just needs to be enough for that constructor to
 * succeed; {@code deploy()}/{@code undeploy()} are overridden so nothing is actually scheduled or
 * submitted.
 *
 * {@code distroEnergyHandlerMap} is keyed by asset id (it has no external routing key, and the
 * asset id survives a portfolio edit -- see the map's own comment). These tests catch stop calls
 * made with the wrong key: a wrong key makes {@code Map.remove} a silent no-op, so the old
 * handler is never undeployed and keeps submitting concurrently with its replacement.
 */
class EmsOptimisationServiceDistroEnergyTest extends Specification {

  static final String ASSET_ID = "distroAsset1"
  static final String PARENT_ID = "optimisationAsset1"

  List<RecordingDistroEnergyHandler> createdHandlers
  List<RecordingDistroGopacsHandler> createdGopacsHandlers
  Map<String, String> handlerConfig
  AssetStorageService assetStorageService
  Map<String, EmsDistroEnergyAsset> storedAssets
  EmsOptimisationService service

  def setupSpec() {
    // Populates the asset model registry (asset type -> attribute descriptors) from this
    // extension's own AssetModelProvider SPI registration, which real asset construction needs.
    // A plain Specification has no container to do this at startup, unlike production and unlike
    // ManagerContainerTrait-based tests.
    ValueUtil.initialise(null)
  }

  def setup() {
    storedAssets = [:]
    assetStorageService = Mock(AssetStorageService)
    // The service reconciles from the saved asset, so the tests keep what they save in storedAssets.
    assetStorageService.find(_ as String) >> { String assetId -> storedAssets[assetId] }
    assetStorageService.find(PARENT_ID, false, EmsEnergyOptimisationAsset.class) >>
            new EmsEnergyOptimisationAsset("parent")
    // Saving a Distro asset looks for a GOPACS sibling to copy the announcement inputs from.
    assetStorageService.findAll(_) >> []

    handlerConfig = [:]
    def handlerContainer = Stub(Container) {
      getConfig() >> { handlerConfig }
      getService(TimerService) >> Stub(TimerService)
      getScheduledExecutor() >> Stub(ScheduledExecutorService)
      getService(AssetPredictedDatapointService) >> Stub(AssetPredictedDatapointService)
      getService(AssetProcessingService) >> Stub(AssetProcessingService)
    }

    createdHandlers = []
    createdGopacsHandlers = []

    def gopacsContainer = Stub(Container) {
      getService(TimerService) >> Stub(TimerService)
      getScheduledExecutor() >> Stub(ScheduledExecutorService)
      getService(AssetStorageService) >> Stub(AssetStorageService)
      getService(AssetProcessingService) >> Stub(AssetProcessingService)
    }

    service = new EmsOptimisationService()
    service.services = Services.builder().withAssetStorageService(assetStorageService).build()
    service.distroEnergyHandlerFactory = new DistroEnergyHandler.Factory(handlerContainer) {
              @Override
              DistroEnergyHandler createHandler(
                      String assetId, AttributeRef powerNetAttributeRef, String portfolio, String clientKey) {
                def handler = new RecordingDistroEnergyHandler(
                        assetId, powerNetAttributeRef, portfolio, clientKey, handlerContainer)
                createdHandlers << handler
                return handler
              }
            }
    def gopacsResource = Stub(DistroGopacsResource)
    service.distroGopacsHandlerFactory = new DistroGopacsHandler.Factory(gopacsContainer) {
              @Override
              DistroGopacsHandler createHandler(
                      String assetId, String portfolio, DistroGopacsHandler.Credentials credentials) {
                def handler = new RecordingDistroGopacsHandler(
                        assetId, portfolio, credentials, gopacsContainer, gopacsResource)
                createdGopacsHandlers << handler
                return handler
              }
            }
  }

  private static EmsDistroEnergyAsset gopacsAsset(
          Boolean enabled, String portfolio = "portfolio-a", String clientSecret = "secret-a") {
    def asset = new EmsDistroEnergyAsset("distro").setId(ASSET_ID).setParentId(PARENT_ID)
            .setGopacsEnabled(enabled)
            .setGopacsPortfolio(portfolio)
            .setGopacsClientId("client-a")
            .setGopacsClientSecret(clientSecret)
    asset.setPortfolio("day-ahead-portfolio")
    return asset
  }

  private static EmsDistroEnergyAsset distroAsset(String portfolio = "portfolio-a", String clientKey = "key-a") {
    def asset = new EmsDistroEnergyAsset("distro").setId(ASSET_ID).setParentId(PARENT_ID)
            .setClientKey(clientKey)
    asset.setPortfolio(portfolio)
    return asset
  }

  private static PersistenceEvent<EmsDistroEnergyAsset> event(
          PersistenceEvent.Cause cause, EmsDistroEnergyAsset asset) {
    return new PersistenceEvent<>(cause, asset, null, null, null)
  }

  /** Commits the change the way Core does, then publishes its persistence event. */
  private void persist(PersistenceEvent.Cause cause, EmsDistroEnergyAsset asset) {
    if (cause == PersistenceEvent.Cause.CREATE || cause == PersistenceEvent.Cause.UPDATE) {
      storedAssets[asset.id] = asset
    } else {
      storedAssets.remove(asset.id)
    }
    service.processAssetChange(event(cause, asset))
  }

  def "CREATE deploys a handler for the asset"() {
    when:
    persist(PersistenceEvent.Cause.CREATE, distroAsset())

    then: "it submits with the asset's own client key"
    createdHandlers.size() == 1
    createdHandlers[0].deployCount == 1
    createdHandlers[0].clientKey == "key-a"
  }

  def "no handler starts without a clientKey on the asset"() {
    when:
    persist(PersistenceEvent.Cause.CREATE, distroAsset("portfolio-a", clientKey))

    then:
    noExceptionThrown()
    createdHandlers.isEmpty()

    where:
    clientKey << [null, "  "]
  }

  def "writing the clientKey attribute restarts the handler with the new key"() {
    given:
    def asset = distroAsset()
    persist(PersistenceEvent.Cause.CREATE, asset)
    def original = createdHandlers[0]

    when: "the clientKey is written as an attribute, as the UI does"
    asset.setClientKey("key-b")
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.CLIENT_KEY.name, "key-b"))

    then: "the old handler stops and a new one submits with the new key"
    original.undeployCount == 1
    createdHandlers.size() == 2
    createdHandlers[1].clientKey == "key-b"
    createdHandlers[1].deployCount == 1

    when: "the clientKey is cleared"
    asset.setClientKey(null)
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.CLIENT_KEY.name, null))

    then: "the handler stops and none replaces it"
    createdHandlers[1].undeployCount == 1
    createdHandlers.size() == 2
  }

  def "DELETE undeploys the handler keyed by asset id, not portfolio"() {
    given: "a deployed handler"
    persist(PersistenceEvent.Cause.CREATE, distroAsset())
    def original = createdHandlers[0]

    when:
    persist(PersistenceEvent.Cause.DELETE, distroAsset())

    then: "the handler for this asset id is undeployed rather than leaked"
    original.undeployCount == 1
  }

  def "the physical removal after DELETE starts no handler again"() {
    given: "a deployed day-ahead and GOPACS order handler"
    def asset = gopacsAsset(true).setClientKey("key-a")
    persist(PersistenceEvent.Cause.CREATE, asset)

    when: "Core soft deletes the asset and later removes it, with the entity still carrying its settings"
    persist(PersistenceEvent.Cause.DELETE, asset)
    persist(PersistenceEvent.Cause.DELETE_FINISHED, asset)

    then: "both handlers stay stopped"
    createdHandlers.size() == 1
    createdHandlers[0].undeployCount == 1
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].undeployCalls == [true]
  }

  def "UPDATE undeploys the old handler before deploying its replacement"() {
    given: "a deployed handler for the original portfolio"
    persist(PersistenceEvent.Cause.CREATE, distroAsset("portfolio-a"))
    def original = createdHandlers[0]

    when: "the portfolio changes"
    persist(PersistenceEvent.Cause.UPDATE, distroAsset("portfolio-b"))

    then: "the old handler is stopped and exactly one new handler replaces it"
    original.undeployCount == 1
    createdHandlers.size() == 2
    createdHandlers[1].deployCount == 1
  }

  def "UPDATE that leaves the portfolio, client key and parent alone keeps the handler"() {
    given:
    persist(PersistenceEvent.Cause.CREATE, distroAsset())

    when:
    persist(PersistenceEvent.Cause.UPDATE, distroAsset())

    then:
    createdHandlers.size() == 1
    createdHandlers[0].undeployCount == 0
  }

  def "UPDATE that moves the asset to another parent restarts the handler on that parent's forecast"() {
    given:
    assetStorageService.find("optimisationAsset2", false, EmsEnergyOptimisationAsset.class) >>
            new EmsEnergyOptimisationAsset("parent2")
    persist(PersistenceEvent.Cause.CREATE, distroAsset())

    when:
    persist(PersistenceEvent.Cause.UPDATE, distroAsset().setParentId("optimisationAsset2"))

    then:
    createdHandlers[0].undeployCount == 1
    createdHandlers.size() == 2
    createdHandlers[1].powerNetAttributeRef.id == "optimisationAsset2"
  }

  def "a save that changes the client key ends with one handler through the attribute event it raises"() {
    given:
    def saved = distroAsset("portfolio-a", "key-b")
    persist(PersistenceEvent.Cause.CREATE, distroAsset())

    when: "the save arrives as a persistence event and as an attribute event"
    persist(PersistenceEvent.Cause.UPDATE, saved)
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.CLIENT_KEY.name, "key-b"))

    then: "the handler restarts once, with the new key"
    createdHandlers[0].undeployCount == 1
    createdHandlers.size() == 2
    createdHandlers[1].clientKey == "key-b"
    createdHandlers[1].undeployCount == 0
  }

  def "config the handler rejects is caught by the service rather than failing it: #label"() {
    given:
    handlerConfig[key] = value

    when:
    persist(PersistenceEvent.Cause.CREATE, distroAsset())

    then: "the constructor throws before a handler exists, and the service keeps going"
    noExceptionThrown()
    createdHandlers.isEmpty()

    where:
    label | key | value
    "zero interval" | DistroEnergyHandler.DISTRO_ENERGY_REQUEST_INTERVAL | "0"
    "negative interval" | DistroEnergyHandler.DISTRO_ENERGY_REQUEST_INTERVAL | "-5"
    "non-numeric interval" | DistroEnergyHandler.DISTRO_ENERGY_REQUEST_INTERVAL | "hourly"
  }

  def "startup deploys the Distro GOPACS order handler in the producer phase"() {
    given:
    def asset = gopacsAsset(true)
    storedAssets[asset.id] = asset
    def context = Stub(DefaultCamelContext)
    def broker = Stub(MessageBrokerService) {
      getContext() >> context
    }
    service.services = Services.builder()
            .withAssetStorageService(assetStorageService)
            .withClientEventService(Stub(ClientEventService))
            .withMessageBrokerService(broker)
            .build()

    when:
    service.start(null)

    then:
    0 * assetStorageService.findAll(_)
    createdGopacsHandlers.isEmpty()

    when:
    service.startProducers(null)

    then:
    1 * assetStorageService.findAll({ AssetQuery query ->
      query.types == [EmsDistroEnergyAsset.simpleName] as String[] &&
      query.attributes?.items?.first()?.name?.value == EmsDistroEnergyAsset.GOPACS_ENABLED.name
    }) >> [asset]
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].deployCount == 1

    cleanup:
    service.stop(null)
  }

  def "the GOPACS order handler runs while gopacsEnabled is true"() {
    when:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true))

    then: "it places orders under the asset's portfolio with the asset's own client"
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].deployCount == 1
    createdGopacsHandlers[0].portfolio == "portfolio-a"
    createdGopacsHandlers[0].credentials == new DistroGopacsHandler.Credentials("client-a", "secret-a")

    when: "the asset is saved again while still enabled"
    persist(PersistenceEvent.Cause.UPDATE, gopacsAsset(true))

    then: "the running handler is left alone"
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].undeployCalls.isEmpty()

    when: "it is disabled"
    persist(PersistenceEvent.Cause.UPDATE, gopacsAsset(false))

    then: "it is stopped for good, canceling its open orders"
    createdGopacsHandlers[0].undeployCalls == [true]
  }

  def "deleting the asset undeploys its GOPACS order handler"() {
    given:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true))

    when:
    persist(PersistenceEvent.Cause.DELETE, gopacsAsset(true))

    then: "it is stopped for good, canceling its open orders"
    createdGopacsHandlers[0].undeployCalls == [true]
  }

  def "stopping the service leaves the open orders for the next start"() {
    given:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true))

    when:
    service.stop(null)

    then:
    createdGopacsHandlers[0].undeployCalls == [false]
  }

  def "only the GOPACS order inputs are routed to the handler, not its own writes"() {
    given:
    def asset = gopacsAsset(true)
    persist(PersistenceEvent.Cause.CREATE, asset)

    when:
    [
      EmsDistroEnergyAsset.GOPACS_CONFIRM_ORDER,
      EmsDistroEnergyAsset.GOPACS_ORDERS,
      EmsDistroEnergyAsset.GOPACS_ORDER_HISTORY,
      EmsDistroEnergyAsset.GOPACS_ORDER_QUANTITY
    ].each {
      service.processAttributeEventEmsDistroEnergyAsset(new AttributeEvent(ASSET_ID, it.name, null))
    }

    then:
    createdGopacsHandlers[0].events == [EmsDistroEnergyAsset.GOPACS_CONFIRM_ORDER.name]
  }

  def "a portfolio change restarts the GOPACS order handler under the new portfolio"() {
    given:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true, "portfolio-a"))

    when:
    persist(PersistenceEvent.Cause.UPDATE, gopacsAsset(true, "portfolio-b"))

    then: "the old handler cancels its open orders and a new one takes over"
    createdGopacsHandlers[0].undeployCalls == [true]
    createdGopacsHandlers.size() == 2
    createdGopacsHandlers[1].portfolio == "portfolio-b"
    createdGopacsHandlers[1].deployCount == 1
  }

  def "writing the gopacsPortfolio attribute starts and restarts the GOPACS order handler"() {
    given: "an enabled asset saved without a gopacsPortfolio, so no handler runs yet"
    def asset = gopacsAsset(true, null)
    persist(PersistenceEvent.Cause.CREATE, asset)
    assert createdGopacsHandlers.isEmpty()

    when: "the gopacsPortfolio is written as an attribute, as the UI does"
    asset.setGopacsPortfolio("portfolio-a")
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.GOPACS_PORTFOLIO.name, "portfolio-a"))

    then: "a handler starts under it"
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].portfolio == "portfolio-a"
    createdGopacsHandlers[0].deployCount == 1

    when: "the gopacsPortfolio attribute changes"
    asset.setGopacsPortfolio("portfolio-b")
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.GOPACS_PORTFOLIO.name, "portfolio-b"))

    then: "the old handler cancels its open orders and a new one takes over"
    createdGopacsHandlers[0].undeployCalls == [true]
    createdGopacsHandlers.size() == 2
    createdGopacsHandlers[1].portfolio == "portfolio-b"
    createdGopacsHandlers[1].deployCount == 1
  }

  def "the GOPACS order handler ignores the day-ahead portfolio"() {
    given:
    def asset = gopacsAsset(true, "slimstrandnet")
    persist(PersistenceEvent.Cause.CREATE, asset)

    when: "the day-ahead portfolio is written as an attribute"
    asset.setPortfolio("slimstrandnet_telemetry_ami")
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.PORTFOLIO.name, "slimstrandnet_telemetry_ami"))

    then: "the GOPACS order handler keeps running under its own portfolio"
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].portfolio == "slimstrandnet"
    createdGopacsHandlers[0].undeployCalls.isEmpty()
  }

  def "no GOPACS order handler starts without a gopacsPortfolio"() {
    when:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true, portfolio))

    then:
    noExceptionThrown()
    createdGopacsHandlers.isEmpty()

    where:
    portfolio << [null, "  "]
  }

  def "no GOPACS order handler starts without the asset's client credentials"() {
    given:
    def asset = gopacsAsset(true).setGopacsClientId(clientId).setGopacsClientSecret(clientSecret)

    when:
    persist(PersistenceEvent.Cause.CREATE, asset)

    then:
    noExceptionThrown()
    createdGopacsHandlers.isEmpty()

    where:
    clientId | clientSecret
    null | "secret-a"
    "client-a" | null
    "  " | "secret-a"
    "client-a" | "  "
  }

  def "a credential change restarts the GOPACS order handler and keeps its orders"() {
    given:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true, "portfolio-a", "secret-a"))

    when: "the secret is rotated"
    persist(PersistenceEvent.Cause.UPDATE, gopacsAsset(true, "portfolio-a", "secret-b"))

    then: "the old handler leaves its open orders for the new one, which uses the new secret"
    createdGopacsHandlers[0].undeployCalls == [false]
    createdGopacsHandlers.size() == 2
    createdGopacsHandlers[1].credentials.clientSecret() == "secret-b"
    createdGopacsHandlers[1].deployCount == 1
  }

  def "a credential change hands the cancels still to retry to the new GOPACS order handler"() {
    given: "a cancel that failed with the old secret and waits for a retry"
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true, "portfolio-a", "secret-a"))
    createdGopacsHandlers[0].cancelRequested << "order-1"

    when: "the new secret is entered"
    persist(PersistenceEvent.Cause.UPDATE, gopacsAsset(true, "portfolio-a", "secret-b"))

    then: "the new handler retries it"
    createdGopacsHandlers[1].cancelRequested == ["order-1"] as Set
  }

  def "an event that carries an older state than the saved asset leaves the GOPACS order handler alone"() {
    given: "the asset saved with both credentials"
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true))

    when: "an event thread that read the asset before the secret was entered takes the lock last"
    service.processAssetChange(event(PersistenceEvent.Cause.UPDATE, gopacsAsset(true, "portfolio-a", null)))

    then: "the handler follows the saved asset instead of canceling the orders as credentials cleared"
    createdGopacsHandlers.size() == 1
    createdGopacsHandlers[0].undeployCalls.isEmpty()
  }

  def "clearing a credential stops the GOPACS order handler for good"() {
    given:
    persist(PersistenceEvent.Cause.CREATE, gopacsAsset(true))

    when:
    persist(PersistenceEvent.Cause.UPDATE, gopacsAsset(true, "portfolio-a", null))

    then: "its open orders are canceled, since nothing could track them afterwards"
    createdGopacsHandlers[0].undeployCalls == [true]
    createdGopacsHandlers.size() == 1
  }

  def "writing a credential attribute restarts the GOPACS order handler"() {
    given:
    def asset = gopacsAsset(true)
    persist(PersistenceEvent.Cause.CREATE, asset)

    when: "the client secret is written as an attribute, as the UI does"
    asset.setGopacsClientSecret("secret-b")
    service.processAttributeEventEmsDistroEnergyAsset(
            new AttributeEvent(ASSET_ID, EmsDistroEnergyAsset.GOPACS_CLIENT_SECRET.name, "secret-b"))

    then:
    createdGopacsHandlers[0].undeployCalls == [false]
    createdGopacsHandlers.size() == 2
    createdGopacsHandlers[1].credentials.clientSecret() == "secret-b"
  }

  def "the client secret never appears in the credentials' string form"() {
    expect:
    !new DistroGopacsHandler.Credentials("client-a", "secret-a").toString().contains("secret-a")
  }

  // Records deploy()/undeploy() calls instead of polling Distro.
  static class RecordingDistroGopacsHandler extends DistroGopacsHandler {
    int deployCount = 0
    List<Boolean> undeployCalls = []
    List<String> events = []

    RecordingDistroGopacsHandler(
    String assetId, String portfolio, DistroGopacsHandler.Credentials credentials,
    Container container, DistroGopacsResource resource) {
      super(assetId, portfolio, credentials, container, resource)
    }

    @Override
    void deploy() {
      deployCount++
    }

    @Override
    void undeploy(boolean cancelOpenOrders) {
      undeployCalls << cancelOpenOrders
    }

    @Override
    void onAttributeEvent(AttributeEvent event) {
      events << event.name
    }
  }

  // Records deploy()/undeploy() calls instead of scheduling submissions or closing a real client.
  static class RecordingDistroEnergyHandler extends DistroEnergyHandler {
    int deployCount = 0
    int undeployCount = 0

    RecordingDistroEnergyHandler(
    String assetId, AttributeRef powerNetAttributeRef, String portfolio, String clientKey, Container container) {
      super(assetId, powerNetAttributeRef, portfolio, clientKey, container)
    }

    @Override
    void deploy() {
      deployCount++
    }

    @Override
    void undeploy() {
      undeployCount++
    }
  }
}
