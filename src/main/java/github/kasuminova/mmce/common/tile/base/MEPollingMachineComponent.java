package github.kasuminova.mmce.common.tile.base;

import appeng.api.networking.IGridNode;
import appeng.api.networking.ticking.IGridTickable;
import appeng.api.networking.ticking.ITickManager;
import appeng.api.networking.ticking.TickRateModulation;
import appeng.api.networking.ticking.TickingRequest;
import appeng.me.GridAccessException;
import github.kasuminova.mmce.common.util.TickManagerHelper;
import hellfirepvp.modularmachinery.ModularMachinery;
import hellfirepvp.modularmachinery.common.CommonProxy.GuiType;
import hellfirepvp.modularmachinery.common.data.Config;
import net.minecraft.nbt.NBTTagCompound;

import javax.annotation.Nonnull;


public abstract class MEPollingMachineComponent extends MEMachineComponent {

    private static final String POLLING_RATE_NBT_KEY = "pollingRate";

    private int pollingRate = 0;
    private boolean isSleeping = false;
    private boolean pendingTickWakeUp = false;
    private boolean loggedTickWakeUpFailure = false;

    public int getPollingRate() {
        return this.pollingRate;
    }

    public void setPollingRate(int ticks) {
        int sanitized = Math.max(0, ticks);
        if (this.pollingRate == sanitized) return;

        this.pollingRate = sanitized;
        this.isSleeping = false;
        this.markForUpdate();
        this.reRegisterTickable();
    }

    public boolean isAdaptivePolling() {
        return this.pollingRate <= 0;
    }

    @Override
    public void gridChanged() {
        super.gridChanged();

        if (this.pendingTickWakeUp) {
            this.wakeTickingDeviceIfNeeded();
        }
    }

    @Nonnull
    public TickingRequest getPollingTickingRequest() {
        if (!this.isAdaptivePolling()) {
            this.isSleeping = false;
            return new TickingRequest(this.pollingRate, this.pollingRate, false, true);
        }

        int min = Math.max(1, Config.meHatchAdaptivePollingMin);
        int max = Math.max(min, Config.meHatchAdaptivePollingMax);
        boolean sleepImmediately = !Config.meHatchAdaptivePollingWaitForSleep && !this.hasWorkToDo();

        this.isSleeping = sleepImmediately;
        return new TickingRequest(min, max, sleepImmediately, true);
    }

    @Nonnull
    public TickRateModulation getInactiveTickRateModulation() {
        this.isSleeping = false;
        return this.isAdaptivePolling() ? TickRateModulation.SLOWER : TickRateModulation.IDLE;
    }

    @Nonnull
    public TickRateModulation getNoWorkTickRateModulation(final int ticksSinceLastCall) {
        if (!this.isAdaptivePolling()) {
            this.isSleeping = false;
            return TickRateModulation.SAME;
        }

        if (this.hasWorkToDo()) {
            this.isSleeping = false;
            return TickRateModulation.SLOWER;
        }

        if (!Config.meHatchAdaptivePollingWaitForSleep) {
            this.isSleeping = true;
            return TickRateModulation.SLEEP;
        }

        // Only sleep if we're at max delay and still have no work to do. This prevents the flow of :
        // 1. Work to do, wake up
        // 2. No work to do, sleep (after 5 ticks)
        // 3. Work to do, wake up immediately
        // Which would cause constant sleeping and waking if the speed is at the right interval,
        // negating the optimization that adaptive polling is supposed to provide.
        // We only wake up on recipe completion if we're sleeping.
        int adaptiveMax = Math.max(1, Math.max(Config.meHatchAdaptivePollingMin, Config.meHatchAdaptivePollingMax));
        if (ticksSinceLastCall >= adaptiveMax) {
            this.isSleeping = true;
            return TickRateModulation.SLEEP;
        }

        this.isSleeping = false;
        return TickRateModulation.SLOWER;
    }

    @Nonnull
    public TickRateModulation getWorkTickRateModulation(final boolean didWork, final int ticksSinceLastCall) {
        if (!this.isAdaptivePolling()) {
            this.isSleeping = false;
            return TickRateModulation.SAME;
        }

        if (didWork) {
            this.isSleeping = false;
            return TickRateModulation.FASTER;
        }

        return this.getNoWorkTickRateModulation(ticksSinceLastCall);
    }

    @Override
    public void markNoUpdate() {
        super.markNoUpdate();

        if (this.pendingTickWakeUp) {
            this.wakeTickingDeviceIfNeeded();
            return;
        }

        this.wakeUpIfAdaptive();
    }

    public void wakeUpIfAdaptive() {
        if (!this.isAdaptivePolling() || !this.isSleeping || !this.hasWorkToDo()) {
            return;
        }

        this.wakeTickingDeviceIfNeeded();
    }

    @Override
    public void validate() {
        super.validate();
        this.queueTickingDeviceWakeUp();
    }

    protected final void queueTickingDeviceWakeUp() {
        if (this.world == null || this.world.isRemote || !this.hasWorkToDo()) {
            return;
        }

        this.pendingTickWakeUp = true;
        this.markNoUpdateSync();
    }

    protected final void wakeTickingDeviceIfNeeded() {
        if (this.world == null || this.world.isRemote) {
            return;
        }

        if (!this.hasWorkToDo()) {
            this.pendingTickWakeUp = false;
            this.loggedTickWakeUpFailure = false;
            return;
        }

        try {
            IGridNode node = this.proxy.getNode();
            if (node == null) {
                this.deferTickWakeUp("the AE node is unavailable");
                return;
            }

            ITickManager tickManager = this.proxy.getTick();
            if (tickManager.alertDevice(node) || tickManager.wakeDevice(node)) {
                this.pendingTickWakeUp = false;
                this.loggedTickWakeUpFailure = false;
                this.isSleeping = false;
                return;
            }

            this.deferTickWakeUp("AE2 has no tick tracker for the node");
        } catch (GridAccessException e) {
            // Retries after AE2 reconnects the node to a grid.
            this.deferTickWakeUp("the AE grid is unavailable");
        }
    }

    private void deferTickWakeUp(final String reason) {
        this.pendingTickWakeUp = true;
        if (this.loggedTickWakeUpFailure) {
            return;
        }

        ModularMachinery.log.warn("Unable to wake {} at {} because {}; it will retry when the AE grid changes.",
            getClass().getSimpleName(), getPos(), reason);
        this.loggedTickWakeUpFailure = true;
    }

    public void writePollingSettings(NBTTagCompound tag) {
        tag.setInteger(POLLING_RATE_NBT_KEY, this.pollingRate);
    }

    public void readPollingSettings(NBTTagCompound tag) {
        if (tag.hasKey(POLLING_RATE_NBT_KEY)) {
            this.setPollingRate(tag.getInteger(POLLING_RATE_NBT_KEY));
        }
    }

    @Override
    public void readCustomNBT(final NBTTagCompound compound) {
        super.readCustomNBT(compound);

        if (compound.hasKey(POLLING_RATE_NBT_KEY)) {
            this.pollingRate = Math.max(0, compound.getInteger(POLLING_RATE_NBT_KEY));
        }
    }

    @Override
    public void writeCustomNBT(final NBTTagCompound compound) {
        super.writeCustomNBT(compound);
        compound.setInteger(POLLING_RATE_NBT_KEY, this.pollingRate);
    }

    private void reRegisterTickable() {
        if (!(this instanceof IGridTickable tickable) || !this.proxy.isReady()) {
            return;
        }

        TickManagerHelper.reRegisterTickable(this.proxy.getNode(), tickable);
    }

    protected abstract boolean hasWorkToDo();

    @Nonnull
    public abstract GuiType getMainGuiType();
}