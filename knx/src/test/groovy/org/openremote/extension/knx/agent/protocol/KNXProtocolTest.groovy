/*
 * Copyright 2017, OpenRemote Inc.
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
package org.openremote.extension.knx.agent.protocol

import org.openremote.manager.agent.AgentService
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.model.Constants
import org.openremote.model.asset.Asset
import org.openremote.model.asset.agent.ConnectionStatus
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.attribute.AttributeRef
import org.openremote.model.util.ValueUtil
import org.openremote.test.ManagerContainerTrait
import spock.lang.Specification
import spock.lang.TempDir
import spock.util.concurrent.PollingConditions
import tuwien.auto.calimero.server.Launcher

import static org.openremote.model.value.MetaItemType.AGENT_LINK

class KNXProtocolTest extends Specification implements ManagerContainerTrait {

  @TempDir
  File tempDir

  def setupSpec() {
    startContainer(defaultConfig(), defaultServices())
  }

  def "pre-extraction KNX assets still exchange commands and status telegrams"() {
    given: "a Calimero gateway on the loopback interface"
    def conditions = new PollingConditions(timeout: 10, delay: 0.2)
    def ni = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
    def file = new File(tempDir, "knx-server-config.xml")
    file.text = getClass().getResource(file.name).text
            .replace("LOOPBACK_ADDRESS", ni.name)
            .replace("APP_DATA", tempDir.absolutePath)
    def knxEmulationServer = new Launcher(file.toURI().toString())
    def knxServerThread = new Thread(knxEmulationServer)
    knxServerThread.start()
    KNXTestingNetworkLink knxTestingNetwork
    def assetStorageService = container.getService(AssetStorageService.class)
    def agentService = container.getService(AgentService.class)
    def assetProcessingService = container.getService(AssetProcessingService.class)

    when: "loading assets serialized by Core 40036c266 before extraction"
    // The fixture uses the same unique JSON keys as PostgreSQL jsonb.
    def (agent, knxThing) = ValueUtil.JSON.readValue(getClass().getResource("legacy.json"), Asset[].class)
    def link = knxThing.getAttribute("light1ToggleOnOff").get().getMetaValue(AGENT_LINK).get()

    then: "the registered types and settings survive the upgrade"
    agent instanceof KNXAgent
    agent.getHost().get() == "127.0.0.1"
    agent.getBindHost().get() == "127.0.0.1"
    agent.getPort().get() == 3671
    agent.isNATMode().get() == false
    agent.isRoutingMode().get() == false
    agent.getMessageSourceAddress().get() == "1.1.1"
    link instanceof KNXAgentLink
    link.id == agent.id
    link.getDpt().get() == "1.001"
    link.getActionGroupAddress().get() == "1/0/17"
    link.getStatusGroupAddress().get() == "0/4/14"
    conditions.eventually {
      knxTestingNetwork = KNXTestingNetworkLink.getInstance()
      assert knxTestingNetwork != null
    }

    when: "deploying the original agent and an invalid one"
    // Match Calimero's choice on machines with multiple loopback addresses.
    def loopbackIP = ni.inetAddresses().filter {
      it instanceof Inet4Address
    }.findFirst().get().hostAddress
    if (loopbackIP != agent.getHost().get()) {
      agent.setHost(loopbackIP).setBindHost(loopbackIP)
    }
    def invalidAgent = new KNXAgent("KNX Agent 2")
            .setRealm(Constants.MASTER_REALM)

    agent = assetStorageService.merge(agent)
    invalidAgent = assetStorageService.merge(invalidAgent)

    then: "a protocol instance should be created for the valid agent but not the invalid one"
    conditions.eventually {
      assert agentService.getAgent(agent.id) != null
      assert agentService.getAgent(invalidAgent.id) != null
      assert agentService.getAgent(agent.id).getAgentStatus().orElse(null) == ConnectionStatus.CONNECTED
      assert agentService.getAgent(invalidAgent.id).getAgentStatus().orElse(null) == ConnectionStatus.ERROR
      assert agentService.getProtocolInstance(agent.id) instanceof KNXProtocol
      assert agentService.getProtocolInstance(invalidAgent.id) == null
    }

    when: "deploying the original linked thing"
    knxThing = assetStorageService.merge(knxThing)

    then: "both group addresses are registered"
    conditions.eventually {
      def protocol = (KNXProtocol) agentService.getProtocolInstance(agent.id)
      def attributeRef = new AttributeRef(knxThing.id, "light1ToggleOnOff")
      synchronized (protocol.attributeStatusMap) {
        assert protocol.attributeStatusMap.get(attributeRef) != null
      }
      // Status monitoring is registered before commands, so wait for both before writing.
      synchronized (protocol.attributeActionMap) {
        assert protocol.attributeActionMap.get(attributeRef) != null
      }
    }

    when: "change light1ToggleOnOff value to 'true'"
    def switchChange = new AttributeEvent(knxThing.getId(), "light1ToggleOnOff", true)
    assetProcessingService.sendAttributeEvent(switchChange)

    then: "the command reaches the action group address"
    conditions.eventually {
      assert knxTestingNetwork.getLastDataReceived() == "0081"
    }

    when: "change light1ToggleOnOff value to 'false'"
    switchChange = new AttributeEvent(knxThing.getId(), "light1ToggleOnOff", false)
    assetProcessingService.sendAttributeEvent(switchChange)

    then: "the command reaches the action group address"
    conditions.eventually {
      assert knxTestingNetwork.getLastDataReceived() == "0080"
      assert assetStorageService.find(knxThing.id).getAttribute("light1ToggleOnOff").get().getValue().orElse(null) == false
    }

    when: "the actuator sends an independent update on the status address"
    knxTestingNetwork.sendStatus("0/4/14", true)

    then: "Manager receives the status through the registered protocol"
    conditions.eventually {
      assert assetStorageService.find(knxThing.id).getAttribute("light1ToggleOnOff").get().getValue().orElse(null) == true
    }

    cleanup: "the server should be stopped"
    if (knxThing?.id) {
      assetStorageService.delete([knxThing.id])
    }
    if (agent?.id) {
      assetStorageService.delete([agent.id])
    }
    if (invalidAgent?.id) {
      assetStorageService.delete([invalidAgent.id])
    }
    knxEmulationServer?.quit()
    knxTestingNetwork?.close()
    knxServerThread?.join(2000)
  }
}
