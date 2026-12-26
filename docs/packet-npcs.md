# Packet NPCs

`ru.arc.paper.npc.PaperPacketNpcs` renders ephemeral player actors without Bukkit
entities, native AI, tracking, collision, chunk tickets or persistence. It targets
Paper 1.21.11 with PacketEvents 2.12.1 and Paper 26.3 with PacketEvents 2.14.0+.
On 26.3 the server registers a dedicated swing packet which carries the hand
and the held item's attack animation. On 1.21.11 hand swings use the entity
animation packet.
`PacketNpcSwingTest` verifies that both hands animate and a neighbouring NPC
stays visible on both protocols. Declare the
`paper-packet-npcs` consumer capability, depend on ArcCore and PacketEvents, and keep
PacketEvents and `arc-core-paper-api` out of the consumer's shaded artifact.

Keep profile resolution, the bounded actor count, navigation, terrain checks,
activity, combat and domain authorization in the consumer. A packet actor is not a
`Player` or `LivingEntity`; services that require native targets need an explicit
domain adaptation. Core performs no skin HTTP request, world mutation or pathfinding.

## Create and own actors

Create the owner, mutate handles and close it on Paper's main thread. Reuse the
consumer runtime's `BudgetedTaskQueue` where it already has one:

```kotlin
val npcs = PaperPacketNpcs(plugin, "residents", nativeWork)
val actor = npcs.spawnPlayer(
    home,
    PacketNpcProfile(residentUuid, "rc_a12b34", textureValue, textureSignature),
)
actor.setEquipment(EquipmentSlot.HAND, tool)
actor.teleport(nextPosition)
actor.headYaw = lookingYaw
actor.pitch = lookingPitch
actor.scale = 0.5
actor.swingMainHand()
actor.setEquipment(EquipmentSlot.HAND, bread)
actor.isUsingMainHand = true
// At the end of the consumer's activity, before restoring its ordinary held item:
actor.isUsingMainHand = false
```

Use `spawnSkeleton(location)` for a native client-side skeleton. Its handle
shares the same visibility, interaction, equipment and cleanup rules. The
client receives no player profile, skin metadata or team for this actor.
Its standing body and eye heights are 1.99 and 1.74 blocks before scaling.
Only standing and riding are supported. Pass the feet location to `sit`.
Skeletons use a vehicle attachment of `.7 * scale` above the feet.

The two-argument owner constructor supplies an owned native queue. The profile's
UUID and ASCII name must be unique within that owner; use internal names rather
than real online player identities. Skin properties are immutable, already
resolved values. The client receives `ADD_PLAYER` with `UPDATE_LISTED=false`
before the `PLAYER` spawn, so skin loading has its profile without a tab-list
entry. A private packet team suppresses the native nameplate and collision.
The profile stays available until retirement, which removes both entity and
profile and deletes its team.

`teleport(Location)` is the authoritative position setter. Small same-world
changes use relative move/look packets, preserving the vanilla remote-player
walking interpolation. Coordinates are quantized to 1/4096 block before computing
deltas, so rounding does not accumulate. A displacement of eight blocks or more
on any axis uses `ENTITY_POSITION_SYNC`, updating both the client position and its
relative-movement base; a world change retires the previous generation. The
1.21.11 `ENTITY_TELEPORT` handler leaves that base unchanged, so using it here
would rewind the first subsequent walking step to the position before the jump.
`bodyYaw`, `headYaw` and `pitch` are independent presentation controls.
`scale` defaults to 1.0 and accepts finite values from 0.25 through 2.0. It sends
the native `minecraft:scale` attribute on spawn and only on later scale changes,
without replacing the actor or its attached displays. Standing, crouching and swimming
`height`, `eyeHeight` and interaction width follow that scale. As in native
1.21.11, sleeping dimensions and eye height remain fixed at 0.2 blocks.
`SWIMMING` is also the native dry crawling pose with a 0.6 block body and
0.4 block eye height before scaling. The consumer checks clearance for standing.
`PacketNpcPose.SLEEPING` plus `sleepingBed` supplies the pose and bed position;
the consumer owns a real, correctly oriented bed and the feet anchor. Waking
clears the bed metadata. The six player equipment slots, swings of either hand
and hurt animation are supported. An equipment item is copied on Paper before encoding.

`isUsingMainHand` starts/stops native continuous item use, including the eating
pose for held food. Both accessors are main-thread only. The consumer owns the
item, activity duration and sound; Core consumes nothing and sends no sound or
swing animation. Equipment precedes use metadata on spawn and combined updates:
the 1.21.11 client captures the active held item when that metadata arrives.
Unchanged values send nothing, pending changes coalesce to the newest state, and
chunk or connection replay restores the current use state. Removing the actor
clears the handle's use state and retires its existing entity/profile generation.

`sit(location)` mounts the player on one invisible client-only marker armor stand
owned by the same frame/connection generation. The location is the player's native
feet origin, as for `teleport`, not the furniture surface. On 1.21.11 the marker has
zero dimensions and its passenger attachment is zero; `Avatar` has a `(0, .6, 0)`
vehicle attachment scaled by `minecraft:scale`, so Core places the marker `.6 * scale`
above the supplied feet. This follows the exact mapped server's
`Entity.positionRider`, `Avatar.STANDING_DIMENSIONS` and `ArmorStand.MARKER_DIMENSIONS`.
Marker metadata is invisible index 0, no-gravity index 5 and marker flag index 15.
The consumer owns arrival, the furniture's real support, occupied space and a safe
adjacent exit. `stand()` removes the mount without choosing an exit; teleporting,
a non-standing pose and removal also end it. Mount changes preserve the actor ID,
profile, admitted lease and display children. Dismount resets the client movement
base before walking resumes. Carrier IDs remain eligible for cleanup after a
partial dismount, including when the latest frame is already standing.

Range defaults to 48 blocks. `isVisibleByDefault`, `showTo` and `hideFrom` express
actor privacy. Each viewer also needs the current world and received chunk.
World/respawn, chunk load/unload, reconnect and retired actors invalidate the
corresponding generation, including a pending spawn that has not yet been sent.

## Attach existing displays

```kotlin
val caption = displays.spawnText(home, Component.text("Житель"))
caption.attachTo(actor)
```

The existing display transformation remains passenger-local. Spawn uses the
actor's pose/scale-aware passenger origin. Use one display owner per carrier, as for a
native player attachment. No second display renderer or periodic world-teleport
fallback is created.

A per-viewer lease becomes available only after the NPC spawn transaction has
been handed to that connection. Display capture and Netty both check that exact
lease, so a delayed display cannot spawn or mount after its carrier retires.
The lease registers child display IDs; NPC cleanup unmounts and destroys those
children before destroying the actor. Chunk/world replay creates a fresh lease,
causing the retained display handles to replay under the new generation.
This is ordered server transport evidence, not a client acknowledgement.

## Input and work bounds

`onInteract` receives `(Player, PacketPlayerNpc, PacketNpcInteraction)` on Paper.
Packet intake accepts only an owned entity ID shown on the same connection,
one pending callback per viewer and at most one accepted callback per 100 ms.
On 1.21.11 the main-hand `INTERACT` following `INTERACT_AT` handles the gesture
once. From 26.1, PacketEvents reports just `INTERACT_AT` for the same gesture
and sends attacks as a separate `ATTACK` packet. Core uses the server protocol
for this decision, including when ViaVersion translates the client connection.

Before dispatch, Core rechecks actor and connection generation, current privacy,
player life/online/world state, received chunk, eye ray versus the pose hitbox,
current interaction reach (bounded at six blocks plus 0.1 tolerance) and block
occlusion. The callback must still validate its own permission, economy, activity
and mutation conditions. Packet IDs or click intent alone never authorize work.

One shared native queue slices viewer capture and actor visibility into batches
of up to sixteen checks. Visibility and interaction query `Player.isChunkSent(long)`
on the server thread for the actor’s chunk. Packet preparation, metadata/equipment
deltas and encoding run on the captured connection's Netty loop through
`PaperVisualPackets`. Each connection retains one newest pending frame and one
retry. Unchanged actors emit nothing. Coalesced swing/hurt counters yield at most
one recent gesture, without replaying an accumulated animation history.

Call and observe `closeAsync()` in the consumer generation's drain. It seals the
owner and cancels its tasks/listeners, while host-owned cleanup continues retiring
actors and connections. The completion means cleanup packets reached write/flush
invocation; a lost channel or terminal failure is explicit. Partial writes retain
entity/profile cleanup identities before a same-channel replacement is allowed.
`close()` only dispatches this operation.

## Version and evidence boundary

The 1.21.11 server's mapped `Entity`, `LivingEntity` and `Avatar` static
`SynchedEntityData.defineId` calls establish the used metadata: pose index 6,
living-flags byte index 8 (`IS_USING=0x01`, `OFF_HAND=0x02`, `SPIN_ATTACK=0x04`),
optional sleeping block index 14, skin-layer byte index 16. Since `Player` now
extends `Avatar`, the historical player skin index 17 is incorrect. The checked
PacketEvents 2.12.1 wrappers provide the matching metadata types and constructors.
Main-hand use writes only `0x01`, leaving off-hand and spin-attack flags clear;
stopping writes `0x00`. `LivingEntity.isUsingItem`, `getUsedItemHand`,
`startUsingItem` and the client branch of `onSyncedDataUpdated` establish those
bits and the equipment-before-metadata requirement. PacketEvents 2.14.0 retains
`EntityDataTypes.BYTE` as `EntityDataType<Byte>`.
Do not broaden this version contract by reusing remembered indices.

`PacketNpcTransportTest` covers 48 actors, idle deltas, relative movement, a summon
followed by an equipment update and walking through the 1.21.11 position decoder, latest
frame admission, sleep/equipment/gestures, lifecycle replay, input admission,
partial-write retirement and display/carrier ordering.
It also covers seated spawn, scale offsets, idle suppression, dismount/walk,
chunk replay, retained child leases and partial-dismount carrier cleanup.
Main-hand-use cases cover spawn/start/stop byte metadata, equipment ordering,
unchanged/coalesced state, independent pose/bed/skin fields, replay and retirement.
`PaperPacketNpcsTest` covers viewer world/range/chunk/session changes, main-thread
input revalidation, item-use accessor ownership/removal and host cleanup. The existing display tests protect the
native attachment route.

These are source/recording-transport checks. Skin appearance, walking/looking
smoothness, bed orientation, mounted cart/caption motion, empty-hand clicks,
native hand-to-mouth eating and two-viewer entry/departure still require
Minecraft-client observation. A successful
build or packet trace does not establish that visual acceptance.
