package com.lyashkotop.noodlemagazine;

import org.schabi.newpipe.extractor.StreamingService;
import org.schabi.newpipe.extractor.plugin.PipePipePlugin;
import org.schabi.newpipe.extractor.plugin.PluginContext;

public final class NoodlePlugin implements PipePipePlugin {
    @Override
    public StreamingService createService(final int serviceId, final PluginContext context) {
        return new NoodleService(serviceId, context.getPreferences());
    }
}
