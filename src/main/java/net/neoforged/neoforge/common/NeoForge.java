/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.common;

import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.event.IModBusEvent;
import net.neoforged.neoforge.event.entity.living.LivingBreatheEvent;
import net.neoforged.neoforge.event.level.ChunkTicketLevelUpdatedEvent;
import net.neoforged.neoforge.event.level.block.CreateFluidSourceEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;

public class NeoForge {
    private static volatile boolean preTickObserved;
    private static volatile boolean postTickObserved;
    private static volatile boolean breatheObserved;
    private static volatile boolean chunkTicketsObserved;

    public static boolean youer$hasChunkTicketListeners() {
        return chunkTicketsObserved;
    }

    public static boolean youer$hasPreTickListeners() {
        return preTickObserved;
    }

    public static boolean youer$hasPostTickListeners() {
        return postTickObserved;
    }

    public static boolean youer$hasBreatheListeners() {
        return breatheObserved;
    }

    /**
     * The NeoForge event bus, used for most events.
     * Also known as the "game" bus.
     */
    public static final IEventBus EVENT_BUS = BusBuilder.builder().startShutdown().classChecker(eventType -> {
        if (IModBusEvent.class.isAssignableFrom(eventType)) {
            throw new IllegalArgumentException("IModBusEvent events are not allowed on the common NeoForge bus! Use a mod bus instead.");
        }
        // The bus checks both @SubscribeEvent methods and lambda listeners
        // before publication. Listener removal never resets the fast path.
        if (eventType.isAssignableFrom(EntityTickEvent.Pre.class)) preTickObserved = true;
        if (eventType.isAssignableFrom(EntityTickEvent.Post.class)) postTickObserved = true;
        if (eventType.isAssignableFrom(LivingBreatheEvent.class)) breatheObserved = true;
        if (eventType.isAssignableFrom(ChunkTicketLevelUpdatedEvent.class)) chunkTicketsObserved = true;
        if (eventType.isAssignableFrom(CreateFluidSourceEvent.class)) {
            CreateFluidSourceEvent.youer$listenerRegistered();
        }
    }).build();
}
