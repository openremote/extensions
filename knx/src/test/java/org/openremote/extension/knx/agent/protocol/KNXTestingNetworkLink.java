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
package org.openremote.extension.knx.agent.protocol;

import java.util.HexFormat;
import java.util.logging.Logger;
import tuwien.auto.calimero.FrameEvent;
import tuwien.auto.calimero.GroupAddress;
import tuwien.auto.calimero.IndividualAddress;
import tuwien.auto.calimero.KNXAddress;
import tuwien.auto.calimero.KNXFormatException;
import tuwien.auto.calimero.KNXTimeoutException;
import tuwien.auto.calimero.Priority;
import tuwien.auto.calimero.cemi.CEMILData;
import tuwien.auto.calimero.link.AbstractLink;
import tuwien.auto.calimero.link.KNXLinkClosedException;
import tuwien.auto.calimero.link.medium.KNXMediumSettings;

public class KNXTestingNetworkLink extends AbstractLink<AutoCloseable> {

  private static final Logger LOG = Logger.getLogger(KNXTestingNetworkLink.class.getName());

  private static volatile KNXTestingNetworkLink instance;
  private volatile String lastDataReceived;

  public KNXTestingNetworkLink(Object... args) throws KNXFormatException {
    super(
        "KNXTestingLink",
        KNXMediumSettings.create(KNXMediumSettings.MEDIUM_TP1, new IndividualAddress("1.1.1")));
    // The connectionless AbstractLink constructor leaves delivery of bus indications disabled.
    notifier.start();
    KNXTestingNetworkLink.instance = this;
  }

  @Override
  protected void onSend(CEMILData msg, boolean waitForCon)
      throws KNXTimeoutException, KNXLinkClosedException {
    if (msg.getDestination().toString().equals("1/0/17")) {
      LOG.info("KNX bus received message: " + msg);
      this.lastDataReceived = HexFormat.of().formatHex(msg.getPayload());
    }
  }

  public void sendStatus(String address, boolean value) throws KNXFormatException {
    byte[] groupWrite = {0, (byte) (value ? 0x81 : 0x80)};
    var indication =
        new CEMILData(
            CEMILData.MC_LDATA_IND,
            new IndividualAddress("1.1.2"),
            new GroupAddress(address),
            groupWrite,
            Priority.NORMAL);
    notifier.frameReceived(new FrameEvent(this, indication));
  }

  public static KNXTestingNetworkLink getInstance() {
    return KNXTestingNetworkLink.instance;
  }

  public String getLastDataReceived() {
    return this.lastDataReceived;
  }

  @Override
  protected void onSend(KNXAddress dst, byte[] msg, boolean waitForCon)
      throws KNXTimeoutException, KNXLinkClosedException {
    throw new UnsupportedOperationException("The test server uses cEMI frames");
  }
}
