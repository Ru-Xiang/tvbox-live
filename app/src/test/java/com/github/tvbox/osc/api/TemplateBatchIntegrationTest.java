package com.github.tvbox.osc.api;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class TemplateBatchIntegrationTest {
    @Test public void singleSourceBatchesKeepSameTemplateLines() {
        ChannelTemplate template = ChannelTemplate.parse("央视频道,#genre#\nCCTV-1\n");
        List<ChannelGroup> original = new ArrayList<>(), batches = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ChannelGroup group = new ChannelGroup("G" + i);
            for (String name : new String[]{"CCTV-1","CCTV-2"}) {
                LiveChannel row = new LiveChannel(name, group.getGroupName());
                row.addSourceUrl("https://tv.example/" + name + "/" + i);
                group.addChannelRef(row);
            }
            original.add(group);
            List<ChannelGroup> batch = template.matchingGroups(Collections.singletonList(group));
            assertEquals(1, batch.get(0).getChannelCount());
            batches.addAll(batch);
        }
        List<String> expected = template.apply(original,0).get(0).getChannels().get(0).getSourceUrls();
        assertEquals(8, expected.size());
        assertEquals(expected, template.apply(batches,0).get(0).getChannels().get(0).getSourceUrls());
    }
}
