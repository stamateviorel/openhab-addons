/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.ocpp.internal.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.ocpp.internal.transport.event.MeterSample;

import eu.chargetime.ocpp.v201.model.types.MeasurandEnum;
import eu.chargetime.ocpp.v201.model.types.MeterValue;
import eu.chargetime.ocpp.v201.model.types.PhaseEnum;
import eu.chargetime.ocpp.v201.model.types.SampledValue;

/**
 * Translation of OCPP 2.0.1 wire values onto the binding's protocol-neutral events.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
class Ocpp201EventsTest {

    @Test
    void measurandsCarryTheirWireSpelling() {
        String[] expected = { "Current.Export", "Current.Import", "Current.Offered", "Energy.Active.Export.Register",
                "Energy.Active.Import.Register", "Energy.Reactive.Export.Register", "Energy.Reactive.Import.Register",
                "Energy.Active.Export.Interval", "Energy.Active.Import.Interval", "Energy.Active.Net",
                "Energy.Reactive.Export.Interval", "Energy.Reactive.Import.Interval", "Energy.Reactive.Net",
                "Energy.Apparent.Net", "Energy.Apparent.Import", "Energy.Apparent.Export", "Frequency",
                "Power.Active.Export", "Power.Active.Import", "Power.Factor", "Power.Offered", "Power.Reactive.Export",
                "Power.Reactive.Import", "SoC", "Voltage" };
        MeasurandEnum[] measurands = MeasurandEnum.values();
        assertEquals(expected.length, measurands.length, "a library upgrade added or removed a measurand");
        for (int i = 0; i < measurands.length; i++) {
            assertEquals(expected[i], Ocpp201Events.wireName(measurands[i]));
        }
    }

    @Test
    void phasesCarryTheirWireSpelling() {
        Map<PhaseEnum, String> expected = Map.of(PhaseEnum.L1, "L1", PhaseEnum.L2, "L2", PhaseEnum.L3, "L3",
                PhaseEnum.N, "N", PhaseEnum.L1_N, "L1-N", PhaseEnum.L2_N, "L2-N", PhaseEnum.L3_N, "L3-N",
                PhaseEnum.L1_L2, "L1-L2", PhaseEnum.L2_L3, "L2-L3", PhaseEnum.L3_L1, "L3-L1");
        expected.forEach((phase, wire) -> assertEquals(wire, Ocpp201Events.wireName(phase)));
    }

    @Test
    void everyConstantIsMapped() {
        for (MeasurandEnum measurand : MeasurandEnum.values()) {
            assertNotNull(Ocpp201Events.wireName(measurand), "unmapped measurand " + measurand);
        }
        for (PhaseEnum phase : PhaseEnum.values()) {
            assertNotNull(Ocpp201Events.wireName(phase), "unmapped phase " + phase);
        }
        assertEquals(25, MeasurandEnum.values().length, "a library upgrade added or removed a measurand");
        assertEquals(10, PhaseEnum.values().length, "a library upgrade added or removed a phase");
    }

    @Test
    void meteringBlocksComeOutOldestFirst() {
        // A transaction event lists its readings in no guaranteed order, and every reader of a sample
        // takes the last block as the latest reading.
        ZonedDateTime latest = ZonedDateTime.now(ZoneOffset.UTC);
        MeterValue[] unordered = { new MeterValue(new SampledValue[] { new SampledValue(33970d) }, latest),
                new MeterValue(new SampledValue[] { new SampledValue(21483d) }, latest.minusHours(9)) };

        MeterSample sample = Ocpp201Events.toMeterSample(1, unordered);

        assertEquals("21483.0", sample.blocks().get(0).readings().get(0).value());
        assertEquals("33970.0", sample.blocks().get(1).readings().get(0).value());
    }

    @Test
    void anAbsentMeasurandOrPhaseStaysAbsent() {
        assertNull(Ocpp201Events.wireName((MeasurandEnum) null));
        assertNull(Ocpp201Events.wireName((PhaseEnum) null));
    }
}
