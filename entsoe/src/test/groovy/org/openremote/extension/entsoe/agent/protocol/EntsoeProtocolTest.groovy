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
package org.openremote.extension.entsoe.agent.protocol

import jakarta.validation.Validation
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.openremote.container.timer.TimerService
import org.openremote.manager.agent.AgentService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetPredictedDatapointService
import org.openremote.model.util.ValueUtil
import org.openremote.model.asset.agent.ConnectionStatus
import org.openremote.model.asset.impl.ThingAsset
import org.openremote.model.attribute.Attribute
import org.openremote.model.attribute.AttributeRef
import org.openremote.model.attribute.MetaItem
import org.openremote.model.datapoint.ValueDatapoint
import org.openremote.model.datapoint.query.AssetDatapointAllQuery
import org.openremote.model.util.ValueUtil
import org.openremote.test.ManagerContainerTrait
import spock.lang.Issue
import spock.lang.Shared
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord

import static org.openremote.model.Constants.MASTER_REALM
import static org.openremote.model.value.MetaItemType.AGENT_LINK
import static org.openremote.model.value.ValueType.NUMBER

@Issue("https://github.com/openremote/core/issues/2599")
class EntsoeProtocolTest extends Specification implements ManagerContainerTrait {
  private static final String DATASET_START = "2026-02-16T23:00:00.000Z"
  private static final String BEFORE_DATASET_START = "2026-02-16T22:00:00.000Z"

  private static final String SEQUENCE_PARAMETER = "classificationSequence_AttributeInstanceComponent.position"

  @Shared
  Map<String, Integer> requestCountByZone = [:].withDefault { 0 }
  @Shared
  def validator = Validation.buildDefaultValidatorFactory().validator
  @Shared
  List<Map<String, Object>> requestLog = Collections.synchronizedList(new ArrayList<>())

  @Shared
  def mockServer = new ClientRequestFilter() {

    @Override
    void filter(ClientRequestContext requestContext) throws IOException {
      // We want the call to take at least 1ms or we get issues with attribute events being ignored as outdated
      Thread.sleep(1)
      def requestUri = requestContext.uri

      if (requestUri.host == "web-api.tp.entsoe.eu" && requestUri.path == "/api") {
        def queryParams = [:]
        requestUri.query?.split("&")?.each { pair ->
          def parts = pair.split("=", 2)
          if (parts.length == 2) {
            queryParams[parts[0]] = parts[1]
          }
        }
        def zone = queryParams["in_Domain"]
        requestLog.add([
          zone : queryParams["in_Domain"],
          periodStart: queryParams["periodStart"],
          periodEnd : queryParams["periodEnd"],
          outDomain: queryParams["out_Domain"],
          documentType: queryParams["documentType"],
          contractType: queryParams["contract_MarketAgreement.type"],
          sequencePresent: queryParams.containsKey(SEQUENCE_PARAMETER),
          sequence: queryParams[SEQUENCE_PARAMETER],
          sequenceCount: requestUri.query.split("&").count {
            it.split("=", 2)[0] == SEQUENCE_PARAMETER
          }
        ])

        String content
        if (zone == "10Y1001A1001A82H") {
          def price = queryParams[SEQUENCE_PARAMETER] == "1" ? "101.11" :
                  queryParams[SEQUENCE_PARAMETER] == "2" ? "202.22" : "303.33"
          content = """<?xml version="1.0" encoding="utf-8"?>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <type>A44</type>
  <TimeSeries>
    <curveType>A01</curveType>
    <Period>
      <timeInterval><start>2026-02-16T23:00Z</start><end>2026-02-16T23:15Z</end></timeInterval>
      <resolution>PT15M</resolution>
      <Point><position>1</position><price.amount>${price}</price.amount></Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
"""
        } else if (zone == "10YBE----------2") {
          content = '''<?xml version="1.0" encoding="utf-8"?>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <mRID>68f443af488b4a0a9c4442bddd8c59c0</mRID>
  <revisionNumber>1</revisionNumber>
  <type>A44</type>
  <sender_MarketParticipant.mRID codingScheme="A01">10X1001A1001A450</sender_MarketParticipant.mRID>
  <sender_MarketParticipant.marketRole.type>A32</sender_MarketParticipant.marketRole.type>
  <receiver_MarketParticipant.mRID codingScheme="A01">10X1001A1001A450</receiver_MarketParticipant.mRID>
  <receiver_MarketParticipant.marketRole.type>A33</receiver_MarketParticipant.marketRole.type>
  <createdDateTime>2026-02-17T09:45:56Z</createdDateTime>
  <period.timeInterval>
    <start>2026-02-16T23:00Z</start>
    <end>2026-02-17T23:00Z</end>
  </period.timeInterval>
  <TimeSeries>
    <mRID>1</mRID>
    <auction.type>A01</auction.type>
    <businessType>A62</businessType>
    <in_Domain.mRID codingScheme="A01">10YBE----------2</in_Domain.mRID>
    <out_Domain.mRID codingScheme="A01">10YBE----------2</out_Domain.mRID>
    <contract_MarketAgreement.type>A01</contract_MarketAgreement.type>
    <currency_Unit.name>EUR</currency_Unit.name>
    <price_Measure_Unit.name>MWH</price_Measure_Unit.name>
    <curveType>A03</curveType>
    <Period>
      <timeInterval>
        <start>2026-02-16T23:00Z</start>
        <end>2026-02-17T23:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>73.24</price.amount>
      </Point>
      <Point>
        <position>2</position>
        <price.amount>69.79</price.amount>
      </Point>
      <Point>
        <position>3</position>
        <price.amount>65.84</price.amount>
      </Point>
      <Point>
        <position>4</position>
        <price.amount>65.05</price.amount>
      </Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
'''
        } else if (zone == "10YNL----------L") {
          content = '''<?xml version="1.0" encoding="utf-8"?>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <mRID>bbf443af488b4a0a9c4442bddd8c59c9</mRID>
  <revisionNumber>1</revisionNumber>
  <type>A44</type>
  <createdDateTime>2026-02-17T09:45:56Z</createdDateTime>
  <period.timeInterval>
    <start>2026-02-16T23:00Z</start>
    <end>2026-02-17T23:00Z</end>
  </period.timeInterval>
  <TimeSeries>
    <mRID>1</mRID>
    <curveType>A03</curveType>
    <Period>
      <timeInterval>
        <start>2026-02-16T23:00Z</start>
        <end>2026-02-17T23:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>81.11</price.amount>
      </Point>
      <Point>
        <position>2</position>
        <price.amount>82.22</price.amount>
      </Point>
      <Point>
        <position>3</position>
        <price.amount>83.33</price.amount>
      </Point>
      <Point>
        <position>4</position>
        <price.amount>84.44</price.amount>
      </Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
'''
        } else if (zone == "10YER----------X") {
          requestCountByZone[zone] = requestCountByZone[zone] + 1

          if (requestCountByZone[zone] == 1) {
            content = '''<?xml version="1.0" encoding="utf-8"?>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <period.timeInterval>
    <start>2026-02-16T23:00Z</start>
    <end>2026-02-17T00:00Z</end>
  </period.timeInterval>
  <TimeSeries>
    <Period>
      <timeInterval>
        <start>2026-02-16T23:00Z</start>
        <end>2026-02-17T00:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>91.11</price.amount>
      </Point>
      <Point>
        <position>2</position>
        <price.amount>92.22</price.amount>
      </Point>
      <Point>
        <position>3</position>
        <price.amount>93.33</price.amount>
      </Point>
      <Point>
        <position>4</position>
        <price.amount>94.44</price.amount>
      </Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
'''
          } else {
            requestContext.abortWith(Response.status(500).build())
            return
          }
        } else if (zone == "10YNDATA-------A") {
          content = '''<?xml version="1.0" encoding="UTF-8"?>
<Acknowledgement_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-1:acknowledgementdocument:7:0">
  <mRID>0985f391-49af-4</mRID>
  <createdDateTime>2026-03-11T06:29:10Z</createdDateTime>
  <Reason>
    <code>999</code>
    <text>No matching data found for Data item ENERGY_PRICES [12.1.D].</text>
  </Reason>
</Acknowledgement_MarketDocument>
'''
        } else if (zone == "10YXXE---------X") {
          content = '''<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE Publication_MarketDocument [
  <!ENTITY xxe SYSTEM "file:///etc/passwd">
]>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <period.timeInterval>
    <start>2026-02-16T23:00Z</start>
    <end>2026-02-17T23:00Z</end>
  </period.timeInterval>
  <TimeSeries>
    <Period>
      <timeInterval>
        <start>2026-02-16T23:00Z</start>
        <end>2026-02-17T23:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>&xxe;</price.amount>
      </Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
'''
        } else if (zone == "10YGAP---------G") {
          content = '''<?xml version="1.0" encoding="utf-8"?>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <period.timeInterval>
    <start>2026-02-16T23:00Z</start>
    <end>2026-02-17T00:00Z</end>
  </period.timeInterval>
  <TimeSeries>
    <curveType>A01</curveType>
    <Period>
      <timeInterval>
        <start>2026-02-16T23:00Z</start>
        <end>2026-02-17T00:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>81.11</price.amount>
      </Point>
      <Point>
        <position>2</position>
        <price.amount>82.22</price.amount>
      </Point>
      <Point>
        <position>4</position>
        <price.amount>84.44</price.amount>
      </Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
'''
        } else if (zone == "10YMULTI-------A") {
          content = '''<?xml version="1.0" encoding="utf-8"?>
<Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
  <period.timeInterval>
    <start>2026-02-16T23:00Z</start>
    <end>2026-02-17T01:00Z</end>
  </period.timeInterval>
  <TimeSeries>
    <mRID>1</mRID>
    <curveType>A03</curveType>
    <Period>
      <timeInterval>
        <start>2026-02-16T23:00Z</start>
        <end>2026-02-17T00:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>51.11</price.amount>
      </Point>
      <Point>
        <position>2</position>
        <price.amount>52.22</price.amount>
      </Point>
    </Period>
    <Period>
      <timeInterval>
        <start>2026-02-17T00:00Z</start>
        <end>2026-02-17T01:00Z</end>
      </timeInterval>
      <resolution>PT15M</resolution>
      <Point>
        <position>1</position>
        <price.amount>53.33</price.amount>
      </Point>
      <Point>
        <position>2</position>
        <price.amount>54.44</price.amount>
      </Point>
    </Period>
  </TimeSeries>
</Publication_MarketDocument>
'''
        } else {
          requestContext.abortWith(Response.serverError().build())
          return
        }

        requestContext.abortWith(Response.ok(content, MediaType.APPLICATION_XML_TYPE).build())
        return
      }

      requestContext.abortWith(Response.serverError().build())
    }
  }

  def "ENTSO-E client applies the read timeout for setting #setting"() {
    given:
    def config = setting == null ? [:] : [OR_ENTSOE_READ_TIMEOUT_MILLIS: setting]
    def client = EntsoeProtocol.createEntsoeClient(config)
    def requestConfig = client.httpEngine().httpClient.config

    expect:
    requestConfig.socketTimeout == expectedMillis
    requestConfig.connectTimeout == 10_000
    requestConfig.connectionRequestTimeout == 5_000

    cleanup:
    client?.close()

    where:
    setting | expectedMillis
    "30000" | 30_000
    null | 10_000
    "invalid" | 10_000
    "0" | 10_000
    "-1" | 10_000
    "2147483648" | 10_000
  }

  def "read timeout warning identifies the ENTSO-E request and its setting"() {
    given:
    def protocol = new EntsoeProtocol(new EntsoeAgent().setSecurityToken("test-token"))
    protocol.timerService = Stub(TimerService) {
      getNow() >> Instant.parse(DATASET_START)
    }
    EntsoeProtocol.initClient([:])
    EntsoeProtocol.client.get().register({ ClientRequestContext ignored ->
      throw new ProcessingException(new SocketTimeoutException("Read timed out"))
    } as ClientRequestFilter)
    List<LogRecord> warnings = []
    def handler = Stub(Handler) {
      publish(_ as LogRecord) >> { LogRecord record ->
        if (record.level == Level.WARNING) {
          warnings.add(record)
        }
      }
    }
    EntsoeProtocol.LOG.addHandler(handler)

    when:
    def healthy = protocol.healthCheck()
    def document = protocol.fetchPricingInformation(protocol.buildApiUrl("10YBE----------2"))

    then:
    !healthy
    document == null
    warnings*.message == [
      "ENTSO-E health check timed out waiting for response data. Configure the read timeout with OR_ENTSOE_READ_TIMEOUT_MILLIS.",
      "ENTSO-E price document request timed out waiting for response data. Configure the read timeout with OR_ENTSOE_READ_TIMEOUT_MILLIS."
    ]
    warnings.every { it.thrown == null }

    cleanup:
    EntsoeProtocol.LOG.removeHandler(handler)
    closeClient()
  }

  def "ENTSO-E integration test writes predicted datapoints from publication document"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "an asset attribute is linked to the ENTSO-E agent"
    def entsoeLink = new EntsoeAgentLink(agent.id)
    entsoeLink.setZone("10YBE----------2")

    asset = new ThingAsset("Energy Price Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, entsoeLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "the attribute is linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    and: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "predicted datapoints are written using period start and resolution"
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef)
      assert datapoints.size() == 96

      def asc = datapoints.sort { it.timestamp }
      def start = Instant.parse(DATASET_START).toEpochMilli()
      def step = 15 * 60 * 1000L

      assert asc[0].timestamp == start
      assert asc[1].timestamp == start + step
      assert asc[2].timestamp == start + (2 * step)
      assert asc[3].timestamp == start + (3 * step)

      assert (asc[0].value as BigDecimal).compareTo(73.24G) == 0
      assert (asc[1].value as BigDecimal).compareTo(69.79G) == 0
      assert (asc[2].value as BigDecimal).compareTo(65.84G) == 0
      assert (asc[3].value as BigDecimal).compareTo(65.05G) == 0
      assert asc[95].timestamp == start + (95 * step)
      assert asc.drop(3).every { (it.value as BigDecimal).compareTo(65.05G) == 0 }
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E integration test filters out points in the past when clock is mid-period"() {
    given: "the container environment is started with clock in the middle of the dataset period"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock("2026-02-16T23:20:00.000Z")
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent and linked attribute are created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    def entsoeLink = new EntsoeAgentLink(agent.id)
    entsoeLink.setZone("10YBE----------2")

    asset = new ThingAsset("Energy Price Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, entsoeLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = null

    then: "the protocol is connected and attribute linked"
    conditions.eventually {
      protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)
      assert protocol != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    when: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "only datapoints after the cutoff time are stored"
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef).sort {
        it.timestamp
      }
      assert datapoints.size() == 94

      def start = Instant.parse(DATASET_START).toEpochMilli()
      def step = 15 * 60 * 1000L

      // The current interval started before now; the forecast stops at the exclusive period end.
      assert datapoints.collect { it.timestamp } == (2..<96).collect { start + it * step }
      assert datapoints.collect {
        it.value as BigDecimal
      } == [65.84G] + Collections.nCopies(93, 65.05G)
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E integration test writes predicted datapoints for 2 linked attributes with different zones"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "2 attributes are linked to the same agent with different zones"
    def beLink = new EntsoeAgentLink(agent.id)
    beLink.setZone("10YBE----------2")
    def nlLink = new EntsoeAgentLink(agent.id)
    nlLink.setZone("10YNL----------L")

    asset = new ThingAsset("Multi Zone Energy Price Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPriceBe", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, beLink)),
            new Attribute<>("energyPriceNl", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, nlLink))
    )
    asset = assetStorageService.merge(asset)

    def beRef = new AttributeRef(asset.id, "energyPriceBe")
    def nlRef = new AttributeRef(asset.id, "energyPriceNl")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "both attributes are linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(beRef)
      assert protocol.getLinkedAttributes().containsKey(nlRef)
    }

    and: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "each attribute receives predicted datapoints for its configured zone"
    conditions.eventually {
      List<ValueDatapoint> beDatapoints = assetPredictedDatapointService.getDatapoints(beRef).sort {
        it.timestamp
      }
      List<ValueDatapoint> nlDatapoints = assetPredictedDatapointService.getDatapoints(nlRef).sort {
        it.timestamp
      }

      assert beDatapoints.size() == 96
      assert nlDatapoints.size() == 96

      assert (beDatapoints[0].value as BigDecimal).compareTo(73.24G) == 0
      assert (beDatapoints[1].value as BigDecimal).compareTo(69.79G) == 0
      assert (beDatapoints[2].value as BigDecimal).compareTo(65.84G) == 0
      assert (beDatapoints[3].value as BigDecimal).compareTo(65.05G) == 0

      assert (nlDatapoints[0].value as BigDecimal).compareTo(81.11G) == 0
      assert (nlDatapoints[1].value as BigDecimal).compareTo(82.22G) == 0
      assert (nlDatapoints[2].value as BigDecimal).compareTo(83.33G) == 0
      assert (nlDatapoints[3].value as BigDecimal).compareTo(84.44G) == 0
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "one zone request supplies both default per-MWh and per-kWh predictions"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    requestLog.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "2 attributes are linked to the same agent with the same zone"
    def link1 = new EntsoeAgentLink(agent.id)
    link1.setZone("10YBE----------2")
    def link2 = new EntsoeAgentLink(agent.id)
    link2.setZone("10YBE----------2")
    link2.setPriceUnit(EntsoeAgentLink.PriceUnit.KWH)

    asset = new ThingAsset("Shared Zone Energy Price Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPriceOne", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, link1)),
            new Attribute<>("energyPriceTwo", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, link2))
    )
    asset = assetStorageService.merge(asset)

    def refOne = new AttributeRef(asset.id, "energyPriceOne")
    def refTwo = new AttributeRef(asset.id, "energyPriceTwo")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "both attributes are linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(refOne)
      assert protocol.getLinkedAttributes().containsKey(refTwo)
    }

    and: "the request log is cleared before the explicit polling update"
    requestLog.clear()

    and: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "both attributes receive datapoints and the shared zone is requested only once"
    conditions.eventually {
      List<ValueDatapoint> datapointsOne = assetPredictedDatapointService.getDatapoints(refOne).sort {
        it.timestamp
      }
      List<ValueDatapoint> datapointsTwo = assetPredictedDatapointService.getDatapoints(refTwo).sort {
        it.timestamp
      }

      assert datapointsOne.size() == 96
      assert datapointsTwo.size() == 96
      assert datapointsOne.first().value == 73.24G
      assert datapointsTwo.first().value == 0.07324G
      assert datapointsOne*.timestamp == datapointsTwo*.timestamp
      assert datapointsOne.collect {
        (it.value as BigDecimal).movePointLeft(3)
      } == datapointsTwo*.value

      assert requestLog.count { it.zone == "10YBE----------2" } == 1
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E link classification sequence is optional and survives setting and clearing"() {
    given:
    def link = ValueUtil.JSON.readValue('{"type":"EntsoeAgentLink","id":"agent-id","zone":"10Y1001A1001A82H"}', EntsoeAgentLink)

    expect:
    link.classificationSequence == null
    validator.validate(link).isEmpty()

    when:
    link.setClassificationSequence(1)
    def restored = ValueUtil.JSON.readValue(ValueUtil.JSON.writeValueAsString(link), EntsoeAgentLink)

    then:
    restored.classificationSequence == 1
    restored.zone == link.zone

    when:
    restored.setClassificationSequence(null)
    restored = ValueUtil.JSON.readValue(ValueUtil.JSON.writeValueAsString(restored), EntsoeAgentLink)
    def schema = ValueUtil.getSchema(EntsoeAgentLink)

    then:
    restored.classificationSequence == null
    schema.path("properties").has("classificationSequence")
    schema.path("properties").path("classificationSequence").path("type").asText() == "integer"
    !schema.path("required").any { it.asText() == "classificationSequence" }
    !schema.path("properties").path("classificationSequence").has("default")
  }

  def "ENTSO-E link classification sequence validates positive integers"() {
    expect:
    validator.validate(new EntsoeAgentLink("agent-id").setZone("10Y1001A1001A82H")
            .setClassificationSequence(sequence)).isEmpty() == valid

    where:
    sequence | valid
    null     | true
    1        | true
    2        | true
    0        | false
    -1       | false
  }

  def "ENTSO-E polls each zone and auction once and routes predictions to matching links"() {
    given:
    requestLog.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)
    EntsoeProtocol.initClient()
    EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def storage = container.getService(AssetStorageService)
    def agents = container.getService(AgentService)
    def predictions = container.getService(AssetPredictedDatapointService)
    EntsoeAgent agent = null
    ThingAsset asset = null
    def configurations = [
      coupledOne: ["10Y1001A1001A82H", 1, 101.11G],
      coupledTwo: ["10Y1001A1001A82H", 1, 101.11G],
      exaa: ["10Y1001A1001A82H", 2, 202.22G],
      unfiltered: ["10Y1001A1001A82H", null, 303.33G],
      belgium: ["10YBE----------2", null, 73.24G],
      netherlands: ["10YNL----------L", null, 81.11G]
    ]

    when:
    agent = storage.merge(new EntsoeAgent("Auction Agent").setRealm(MASTER_REALM).setSecurityToken("test-token"))

    then: "startup probes Belgium without a sequence"
    conditions.eventually {
      assert agents.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
      assert requestLog.size() == 1
      assert requestLog[0].zone == "10YBE----------2"
      assert !requestLog[0].sequencePresent
      assert requestLog[0].sequenceCount == 0
    }

    when:
    asset = new ThingAsset("Auction Prices").setRealm(MASTER_REALM)
    configurations.each { name, config ->
      asset.addOrReplaceAttributes(new Attribute<>(name, NUMBER).addOrReplaceMeta(new MetaItem<>(AGENT_LINK,
              new EntsoeAgentLink(agent.id).setZone(config[0]).setClassificationSequence(config[1]))))
    }
    asset = storage.merge(asset)
    def protocol = (EntsoeProtocol) agents.getProtocolInstance(agent.id)

    then:
    conditions.eventually {
      assert protocol.getLinkedAttributes().size() == configurations.size()
    }

    when: "one poll runs with the pseudo clock held before the prediction window"
    requestLog.clear()
    protocol.updateAllLinkedAttributes()

    then:
    requestLog.size() == 5
    requestLog.every {
      it.documentType == "A44" && it.contractType == "A01" && it.outDomain == it.zone
    }
    requestLog.every { it.periodStart == "202602162200" && it.periodEnd == "202602172200" }
    requestLog.count {
      it.zone == "10Y1001A1001A82H" && it.sequence == "1" && it.sequenceCount == 1
    } == 1
    requestLog.count {
      it.zone == "10Y1001A1001A82H" && it.sequence == "2" && it.sequenceCount == 1
    } == 1
    ["10Y1001A1001A82H", "10YBE----------2", "10YNL----------L"].every { zone ->
      requestLog.count { it.zone == zone && !it.sequencePresent && it.sequenceCount == 0 } == 1
    }
    conditions.eventually {
      configurations.each { name, config ->
        def points = predictions.getDatapoints(new AttributeRef(asset.id, name))
        assert points.find {
          it.timestamp == Instant.parse(DATASET_START).toEpochMilli()
        }.value == config[2]
      }
    }

    when: "a saved filtered link is cleared"
    asset.getAttribute("coupledOne").get().addOrReplaceMeta(new MetaItem<>(AGENT_LINK,
            new EntsoeAgentLink(agent.id).setZone("10Y1001A1001A82H").setClassificationSequence(null)))
    asset = storage.merge(asset)

    then:
    conditions.eventually {
      def linked = protocol.getLinkedAttributes().get(new AttributeRef(asset.id, "coupledOne"))
      assert agent.getAgentLink(linked).classificationSequence == null
    }

    when:
    requestLog.clear()
    protocol.updateAllLinkedAttributes()

    then:
    requestLog.size() == 5
    requestLog.count { it.zone == "10Y1001A1001A82H" && !it.sequencePresent } == 1
    conditions.eventually {
      assert predictions.getDatapoints(new AttributeRef(asset.id, "coupledOne"))
      .find { it.timestamp == Instant.parse(DATASET_START).toEpochMilli() }.value == 303.33G
      assert predictions.getDatapoints(new AttributeRef(asset.id, "coupledTwo"))
      .find { it.timestamp == Instant.parse(DATASET_START).toEpochMilli() }.value == 101.11G
    }

    cleanup:
    if (asset?.id) storage.delete([asset.id])
    if (agent?.id) storage.delete([agent.id])
    closeClient()
  }

  def "ENTSO-E integration test keeps existing predicted datapoints when subsequent poll fetch fails"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "an attribute is linked to a zone that fails after first successful fetch"
    def errLink = new EntsoeAgentLink(agent.id)
    errLink.setZone("10YER----------X")

    asset = new ThingAsset("Error On Second Poll Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, errLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "the attribute is linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    and: "first poll succeeds"
    protocol.updateAllLinkedAttributes()

    then: "predicted datapoints are written"
    def firstSnapshot
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef).sort {
        it.timestamp
      }
      assert datapoints.size() == 4
      assert (datapoints[0].value as BigDecimal).compareTo(91.11G) == 0
      assert (datapoints[1].value as BigDecimal).compareTo(92.22G) == 0
      assert (datapoints[2].value as BigDecimal).compareTo(93.33G) == 0
      assert (datapoints[3].value as BigDecimal).compareTo(94.44G) == 0
      firstSnapshot = datapoints.collect { [it.timestamp, (it.value as BigDecimal)] }
    }

    when: "next poll cycle fetch fails"
    protocol.updateAllLinkedAttributes()

    then: "existing predicted datapoints remain available"
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef).sort {
        it.timestamp
      }
      assert datapoints.size() == 4
      assert firstSnapshot != null
      assert datapoints.collect { [it.timestamp, (it.value as BigDecimal)] } == firstSnapshot
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "#curveType unavailable prices replace stored predictions and can become available again"() {
    given: "a real prediction store and a protocol with a fixed clock"
    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def predictionService = container.getService(AssetPredictedDatapointService.class)
    def protocol = new EntsoeProtocol(new EntsoeAgent())
    protocol.timerService = container.getService(TimerService.class)
    protocol.predictedDatapointService = predictionService
    def attribute = new Attribute<>("energyPrice", NUMBER)
    def asset = assetStorageService.merge(new ThingAsset("Unavailable Price Asset")
            .setRealm(MASTER_REALM).addOrReplaceAttributes(attribute))
    def ref = new AttributeRef(asset.id, attribute.name)
    attribute.addOrReplaceMeta(new MetaItem<>(AGENT_LINK,
            new EntsoeAgentLink().setPriceUnit(EntsoeAgentLink.PriceUnit.KWH)))
    def linkedAttributes = [new AbstractMap.SimpleEntry<>(ref, attribute)]
    def start = Instant.parse(DATASET_START)
    def timestamp = { long offset -> start.plusSeconds(offset).toEpochMilli() }
    def document = { List<List> points ->
      def pointXml = points.collect { point ->
        "<Point><position>${point[0]}</position>" +
                (point[1] == null ? "" : "<price.amount>${point[1]}</price.amount>") + "</Point>"
      }.join("")
      def xml = """
        <Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
          <TimeSeries><curveType>${curveType}</curveType><Period>
            <timeInterval><start>${start}</start><end>${start.plusSeconds(3600)}</end></timeInterval>
            <resolution>PT15M</resolution>${pointXml}
          </Period></TimeSeries>
        </Publication_MarketDocument>
      """
      protocol.unmarshalPublicationMarketDocument(xml)
    }
    def snapshot = {
      predictionService.getDatapoints(ref).sort { it.timestamp }.collect {
        [it.timestamp, it.value as BigDecimal]
      }
    }
    def initialPoints = [[1, -4.25], [2, 0], [3, 82], [4, 83]]
    predictionService.updateValues(ref.id, ref.name, [
      new ValueDatapoint<>(timestamp(-900), 70G),
      new ValueDatapoint<>(timestamp(3600), 100G)
    ])
    protocol.applyPricingInformation("test-zone", document(initialPoints), linkedAttributes)
    def expectedTimes = [-900, 0, 900, 1800, 2700, 3600].collect { timestamp(it) }

    expect: "the initial prices are persisted"
    snapshot() == [expectedTimes, [70G, -0.00425G, 0G, 0.082G, 0.083G, 100G]].transpose()

    when: "a subsequent publication explicitly marks middle intervals unavailable"
    protocol.applyPricingInformation("test-zone", document(unavailablePoints), linkedAttributes)

    then: "null values replace stale prices, preserving values outside the period"
    snapshot() == [expectedTimes, [70G, 0.08G, null, null, 0.09G, 100G]].transpose()

    when: "the whole period becomes unavailable"
    protocol.applyPricingInformation("test-zone", document(allUnavailablePoints), linkedAttributes)

    then: "all its prices are cleared, including when there are no available prices to write"
    snapshot() == [expectedTimes, [70G, null, null, null, null, 100G]].transpose()

    when: "prices become available again"
    protocol.applyPricingInformation("test-zone", document(initialPoints), linkedAttributes)

    then: "prices replace the unavailable values"
    snapshot() == [expectedTimes, [70G, -0.00425G, 0G, 0.082G, 0.083G, 100G]].transpose()

    cleanup:
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    closeClient()

    where:
    curveType | unavailablePoints | allUnavailablePoints
    "A01" | [[1, 80], [2, null], [3, null], [4, 90]] | [[1, null], [2, null], [3, null], [4, null]]
    "A03" | [[1, 80], [2, null], [4, 90]] | [[1, null]]
  }

  def "core numeric prediction query preserves null, zero, and negative prices"() {
    given:
    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def predictionService = container.getService(AssetPredictedDatapointService.class)
    def asset = assetStorageService.merge(new ThingAsset("Null Query Asset")
            .setRealm(MASTER_REALM).addOrReplaceAttributes(new Attribute<>("energyPrice", NUMBER)))
    def start = Instant.parse(DATASET_START).toEpochMilli()
    def values = [-5G, 0G, null, 90G]
    def timestamps = (0..3).collect { start + it * 900_000L }
    predictionService.updateValues(asset.id, "energyPrice", (0..3).collect {
      new ValueDatapoint<>(timestamps[it], values[it])
    })

    when:
    def result = predictionService.queryDatapoints(asset.id, "energyPrice",
            new AssetDatapointAllQuery(timestamps.first(), timestamps.last())).sort {
              it.timestamp
            }

    then:
    result.collect { it.timestamp } == timestamps
    result.collect { it.value as BigDecimal } == values

    cleanup:
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
  }

  def "#curveType updates stored predictions in period gaps: #scenario"() {
    given: "stored predictions including timestamps off the returned resolution grids"
    def container = startContainer(defaultConfig(), defaultServices())
    def start = Instant.parse(DATASET_START)
    setPseudoClock(start.plusSeconds(nowOffset).toString())
    def assetStorageService = container.getService(AssetStorageService.class)
    def predictionService = container.getService(AssetPredictedDatapointService.class)
    def protocol = new EntsoeProtocol(new EntsoeAgent())
    protocol.timerService = Stub(TimerService) {
      getCurrentTimeMillis() >> start.plusSeconds(nowOffset).toEpochMilli()
    }
    protocol.predictedDatapointService = predictionService
    def attribute = new Attribute<>("energyPrice", NUMBER)
    def asset = assetStorageService.merge(new ThingAsset("Period Gap Asset")
            .setRealm(MASTER_REALM).addOrReplaceAttributes(attribute))
    attribute.addOrReplaceMeta(new MetaItem<>(AGENT_LINK, new EntsoeAgentLink()))
    def ref = new AttributeRef(asset.id, attribute.name)
    def timestamp = { long offset -> start.plusSeconds(offset).toEpochMilli() }
    def offsets = [-900, 0, 900, 1200, 1800, 2700, 3600, 4500]
    if (scenario == "no stored predictions in gap") {
      offsets = offsets.findAll { it < 900 || it >= 2700 }
    }
    predictionService.updateValues(ref.id, ref.name, offsets.collect {
      new ValueDatapoint<>(timestamp(it), 80G)
    })
    def period = { long from, long to, String resolution, int price ->
      """<Period>
        <timeInterval><start>${start.plusSeconds(from)}</start><end>${start.plusSeconds(to)}</end></timeInterval>
        <resolution>${resolution}</resolution><Point><position>1</position><price.amount>${price}</price.amount></Point>
      </Period>"""
    }
    def periods = [period(0, 900, "PT15M", 90), period(2700, 4500, "PT30M", 100)]
    if (scenario == "reversed periods") {
      periods = periods.reverse()
    }
    def extraSeries = ""
    switch (scenario) {
      case "another series covers the gap":
        extraSeries = "<TimeSeries><curveType>A03</curveType>${period(900, 2700, "PT30M", 95)}</TimeSeries>"
        break
      case "incomplete A01 period":
        extraSeries = "<TimeSeries><curveType>A01</curveType>${period(900, 2700, "PT15M", 999)}</TimeSeries>"
        break
      case "malformed price":
        periods.add(period(900, 2700, "PT15M", 999).replace("</Period>",
                "<Point><position>2</position><price.amount>broken</price.amount></Point></Period>"))
        break
      case "invalid timing":
        periods.add(period(900, 1800, "invalid", 999))
        break
      case "empty period":
        periods.add("<Period/>")
        break
      case "unsupported series":
        extraSeries = "<TimeSeries><curveType>A99</curveType>${period(900, 2700, "PT30M", 999)}</TimeSeries>"
        break
      case "unsupported price unit":
      case "blank price unit":
        def unit = scenario == "blank price unit" ? " " : "KWH"
        extraSeries = "<TimeSeries><price_Measure_Unit.name>${unit}</price_Measure_Unit.name>" +
                "${period(900, 2700, "PT30M", 999)}</TimeSeries>"
        break
      case "empty series":
        extraSeries = "<TimeSeries><curveType>A03</curveType></TimeSeries>"
        break
    }
    def xml = """
      <Publication_MarketDocument xmlns="urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3">
        <TimeSeries><curveType>${curveType}</curveType>${periods.join("")}</TimeSeries>${extraSeries}
      </Publication_MarketDocument>
    """
    def expected = offsets.collectEntries { [(timestamp(it)): 80G] }
    if (nowOffset <= 0) {
      expected[timestamp(0)] = 90G
    }
    expected[timestamp(2700)] = 100G
    if (scenario == "another series covers the gap") {
      expected[timestamp(900)] = 95G
    }
    clearedOffsets.each { expected[timestamp(it)] = null }

    when: "the publication is applied to the prediction store"
    protocol.applyPricingInformation("test-zone", protocol.unmarshalPublicationMarketDocument(xml),
            [new AbstractMap.SimpleEntry<>(ref, attribute)])

    then: "only future predictions in confirmed gaps become null and all entries remain"
    def stored = predictionService.getDatapoints(ref)
    stored.size() == offsets.size()
    stored.collectEntries { [(it.timestamp): it.value as BigDecimal] } == expected

    when: "the same publication is applied again, including already-null gap entries"
    protocol.applyPricingInformation("test-zone", protocol.unmarshalPublicationMarketDocument(xml),
            [new AbstractMap.SimpleEntry<>(ref, attribute)])

    then: "the stored predictions remain unchanged"
    predictionService.getDatapoints(ref).collectEntries {
      [(it.timestamp): it.value as BigDecimal]
    } == expected

    cleanup:
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    closeClient()

    where:
    [curveType, scenario, nowOffset, clearedOffsets] << ["A01", "A03"].collectMany { type ->
      [
        [type, "separate periods", -900, [900, 1200, 1800]],
        [type, "reversed periods", -900, [900, 1200, 1800]],
        [type, "partly historical gap", 1200, [1200, 1800]],
        [type, "another series covers the gap", -900, []],
        [type, "no stored predictions in gap", -900, []],
        [type, "incomplete A01 period", -900, []],
        [type, "malformed price", -900, []],
        [type, "invalid timing", -900, []],
        [type, "empty period", -900, []],
        [type, "unsupported series", -900, []],
        [type, "unsupported price unit", -900, []],
        [type, "blank price unit", -900, []],
        [type, "empty series", -900, []]
      ]
    }
  }

  def "ENTSO-E integration test handles no-data acknowledgement response cleanly"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "an attribute is linked to a zone that returns no-data acknowledgement"
    def noDataLink = new EntsoeAgentLink(agent.id)
    noDataLink.setZone("10YNDATA-------A")

    asset = new ThingAsset("No Data Zone Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, noDataLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "the attribute is linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    and: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "no predicted datapoints are written and no exception escapes"
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef)
      assert datapoints.isEmpty()
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E integration test rejects XML with DTD and external entity declarations"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "an attribute is linked to a zone that returns XML with a DTD and external entity"
    def unsafeXmlLink = new EntsoeAgentLink(agent.id)
    unsafeXmlLink.setZone("10YXXE---------X")

    asset = new ThingAsset("Unsafe XML Zone Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, unsafeXmlLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "the attribute is linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    and: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "the unsafe XML is rejected and no predicted datapoints are written"
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef)
      assert datapoints.isEmpty()
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E integration test rejects an A01 period with a missing intermediate position"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent and linked attribute are created for a zone with a missing point position"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    def gapLink = new EntsoeAgentLink(agent.id)
    gapLink.setZone("10YGAP---------G")

    asset = new ThingAsset("Gap Position Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, gapLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = null

    then: "the protocol is connected and attribute linked"
    conditions.eventually {
      protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)
      assert protocol != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    when: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "the incomplete A01 period produces no predicted datapoints"
    assetPredictedDatapointService.getDatapoints(attributeRef).isEmpty()

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E integration test supports multiple periods in a single timeseries"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    def assetPredictedDatapointService = container.getService(AssetPredictedDatapointService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent and linked attribute are created for a zone with multiple periods in one timeseries"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    def multiPeriodLink = new EntsoeAgentLink(agent.id)
    multiPeriodLink.setZone("10YMULTI-------A")

    asset = new ThingAsset("Multi Period Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, multiPeriodLink))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = null

    then: "the protocol is connected and attribute linked"
    conditions.eventually {
      protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)
      assert protocol != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    when: "a polling update is triggered"
    protocol.updateAllLinkedAttributes()

    then: "datapoints are produced from all periods in order"
    conditions.eventually {
      List<ValueDatapoint> datapoints = assetPredictedDatapointService.getDatapoints(attributeRef).sort {
        it.timestamp
      }
      assert datapoints.size() == 8

      def firstPeriodStart = Instant.parse(DATASET_START).toEpochMilli()
      def secondPeriodStart = Instant.parse("2026-02-17T00:00:00.000Z").toEpochMilli()
      def step = 15 * 60 * 1000L

      assert datapoints.collect { it.timestamp } ==
      (0..<4).collect {
        firstPeriodStart + it * step
      } + (0..<4).collect {
        secondPeriodStart + it * step
      }
      // Each final A03 block extends to its own exclusive period end, then positions restart.
      assert datapoints.collect { it.value as BigDecimal } ==
      [51.11G, 52.22G, 52.22G, 52.22G, 53.33G, 54.44G, 54.44G, 54.44G]
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "the agent link schema and stored links use the same price unit choices"() {
    given:
    ValueUtil.initialise(null)
    def schema = ValueUtil.getSchema(EntsoeAgentLink)
    def unitChoices = schema.findValue("priceUnit").get("enum")

    expect:
    unitChoices.collect { it.asText() } as Set == ["MWh", "kWh"] as Set
    ValueUtil.parse('{"type":"EntsoeAgentLink"}', EntsoeAgentLink).get().priceUnit == EntsoeAgentLink.PriceUnit.MWH
    [MWh: EntsoeAgentLink.PriceUnit.MWH, kWh: EntsoeAgentLink.PriceUnit.KWH].each { label, unit ->
      def link = new EntsoeAgentLink("test-agent").setPriceUnit(unit)
      def stored = ValueUtil.JSON.valueToTree(link)
      assert stored.get("priceUnit").asText() == label
      assert ValueUtil.JSON.treeToValue(stored, EntsoeAgentLink).priceUnit == unit
    }
  }

  def "ENTSO-E agent link validates zone against EIC regex pattern"() {
    given: "an ENTSO-E agent link"
    def link = new EntsoeAgentLink("agent-id")

    expect: "zone validation follows the EIC regex"
    link.setZone(zoneId)
    validator.validate(link).isEmpty() == valid

    where:
    zoneId || valid
    "10YBE----------2" || true
    "10YNL----------L" || true
    "10YGAP---------G" || true
    "1YBE----------2" || false
    "10yBE----------2" || false
    "10YBE----------" || false
    "10YBE----------22" || false
    "10YBE_____-----2" || false
    "10YNDATA-------A" || true
    "10YMULTI-------A" || true
    "10YXXE---------X" || true
  }

  def "ENTSO-E integration test updates requested period range when clock advances by one day"() {
    given: "the container environment is started"
    requestCountByZone.clear()
    requestLog.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)
    def periodFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmm").withZone(ZoneId.of("UTC"))

    EntsoeProtocol.initClient([:])

    if (!EntsoeProtocol.client.get().configuration.isRegistered(mockServer)) {
      EntsoeProtocol.client.get().register(mockServer, Integer.MAX_VALUE)
    }

    def container = startContainer(defaultConfig(), defaultServices())
    def assetStorageService = container.getService(AssetStorageService.class)
    def agentService = container.getService(AgentService.class)
    EntsoeAgent agent = null
    ThingAsset asset = null

    when: "an ENTSO-E agent is created"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent = assetStorageService.merge(agent)

    then: "the protocol instance for the agent should be created and connected"
    conditions.eventually {
      assert agentService.getProtocolInstance(agent.id) != null
      assert ((EntsoeProtocol) agentService.getProtocolInstance(agent.id)) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
    }

    when: "an asset attribute is linked to the ENTSO-E agent"
    def link = new EntsoeAgentLink(agent.id)
    link.setZone("10YBE----------2")

    asset = new ThingAsset("Time Range Asset")
            .setRealm(MASTER_REALM)
            .addOrReplaceAttributes(
            new Attribute<>("energyPrice", NUMBER)
            .addOrReplaceMeta(new MetaItem<>(AGENT_LINK, link))
    )
    asset = assetStorageService.merge(asset)

    def attributeRef = new AttributeRef(asset.id, "energyPrice")
    def protocol = (EntsoeProtocol) agentService.getProtocolInstance(agent.id)

    and: "the attribute is linked by protocol"
    conditions.eventually {
      assert protocol.getLinkedAttributes().containsKey(attributeRef)
    }

    and: "an update is triggered at the fixed time"
    stopPseudoClock()
    setPseudoClock("2026-02-10T10:15:00.000Z")
    def fixedNow = Instant.parse("2026-02-10T10:15:00.000Z")
    requestLog.clear()
    protocol.updateAllLinkedAttributes()

    then: "request periodStart/periodEnd use the fixed clock time"
    conditions.eventually {
      assert requestLog.any {
        it.zone == "10YBE----------2" &&
                it.periodStart == periodFormatter.format(fixedNow) &&
                it.periodEnd == periodFormatter.format(fixedNow.plus(1, java.time.temporal.ChronoUnit.DAYS))
      }
    }

    when: "clock advances by one day and another update is triggered"
    advancePseudoClock(1, TimeUnit.DAYS, container)
    def nextNow = fixedNow.plus(1, java.time.temporal.ChronoUnit.DAYS)
    requestLog.clear()
    protocol.updateAllLinkedAttributes()

    then: "request periodStart/periodEnd are shifted by one day"
    conditions.eventually {
      assert requestLog.any {
        it.zone == "10YBE----------2" &&
                it.periodStart == periodFormatter.format(nextNow) &&
                it.periodEnd == periodFormatter.format(nextNow.plus(1, java.time.temporal.ChronoUnit.DAYS))
      }
    }

    cleanup: "remove created assets and mock client"
    if (asset?.id) {
      assetStorageService.delete([asset.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  def "ENTSO-E scheduled polling continues after RuntimeException in updateAllLinkedAttributes"() {
    given: "the container environment is started with a pseudo clock"
    requestCountByZone.clear()
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)

    def container = startContainer(defaultConfig(), defaultServices())
    setPseudoClock(BEFORE_DATASET_START)
    def assetStorageService = container.getService(AssetStorageService.class)
    EntsoeAgent agent = null
    ThrowingEntsoeProtocol protocol = null

    when: "a protocol schedules polling and the scheduled task throws a RuntimeException"
    agent = new EntsoeAgent("ENTSO-E Agent")
            .setRealm(MASTER_REALM)
            .setSecurityToken("test-token")
    agent.getAttributes().getOrCreate(org.openremote.model.asset.agent.Agent.POLLING_MILLIS).setValue(1000)
    agent = assetStorageService.merge(agent)

    protocol = new ThrowingEntsoeProtocol(agent)
    protocol.start(container)

    and: "the clock advances beyond the initial delay and several polling intervals"
    advancePseudoClock(10, TimeUnit.SECONDS, container)

    then: "the scheduled task keeps running on the defined schedule despite failures"
    conditions.eventually {
      assert protocol.invocationCount.get() >= 3
      assert protocol.pollingFuture != null
      assert !protocol.pollingFuture.isDone()
    }

    when: "the clock advances further"
    advancePseudoClock(10, TimeUnit.SECONDS, container)

    then: "more scheduled executions continue to happen"
    conditions.eventually {
      assert protocol.invocationCount.get() >= 6
      assert !protocol.pollingFuture.isDone()
    }

    cleanup: "cancel the scheduled task and remove created assets"
    if (protocol?.pollingFuture != null) {
      protocol.pollingFuture.cancel(true)
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    closeClient()
  }

  static class ThrowingEntsoeProtocol extends EntsoeProtocol {
    final AtomicInteger invocationCount = new AtomicInteger()

    ThrowingEntsoeProtocol(EntsoeAgent agent) {
      super(agent)
    }

    @Override
    protected boolean healthCheck() {
      return true
    }

    @Override
    protected void doStart(org.openremote.model.Container container) throws Exception {
      restartPollingWithInitialDelay()
    }

    @Override
    protected void updateAllLinkedAttributes() {
      invocationCount.incrementAndGet()
      throw new RuntimeException("Synthetic scheduled polling failure")
    }
  }

  protected static void closeClient() {
    synchronized (EntsoeProtocol.client) {
      def existingClient = EntsoeProtocol.client.getAndSet(null)
      if (existingClient != null) {
        existingClient.close()
      }
    }
  }
}
