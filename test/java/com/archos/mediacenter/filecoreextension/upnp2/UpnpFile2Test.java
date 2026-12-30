package com.archos.mediacenter.filecoreextension.upnp2;

import static org.junit.Assert.*;

import android.net.Uri;

import com.archos.filecorelibrary.MetaFile2;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.jupnp.support.contentdirectory.DIDLParser;
import org.jupnp.support.model.DIDLContent;
import org.jupnp.support.model.Res;
import org.jupnp.support.model.item.Item;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class UpnpFile2Test {

    /**
     * The exact shape of a <res> element that Kodi sends: no `size` attribute,
     * only `duration` and `protocolInfo`. If this changes, our regression
     * coverage is stale.
     */
    private static final String KODI_DIDL =
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
        "            xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
        "            xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
        "  <item id=\"1\" parentID=\"0\" restricted=\"1\">" +
        "    <dc:title>Trespasses - S01E01 : Episode 1</dc:title>" +
        "    <upnp:class>object.item.videoItem.videoBroadcast</upnp:class>" +
        "    <res duration=\"0:55:49.000\" " +
        "         protocolInfo=\"http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0\">" +
        "      http://192.168.1.4:1778/x/Trespasses%20-%20S01E01.mkv" +
        "    </res>" +
        "  </item>" +
        "</DIDL-Lite>";

    /**
     * Documents jUPnP's behaviour: when `size` is absent, getSize() returns
     * null rather than 0L. This is what UpnpFile2 trips over.
     */
    @Test
    public void jupnpReturnsNullSizeForKodiStyleRes() throws Exception {
        DIDLContent content = new DIDLParser().parse(KODI_DIDL);
        Item item = content.getItems().get(0);
        Res res = item.getFirstResource();
        assertNotNull(res);
        assertNull("Kodi omits size, so jUPnP returns null",
                   res.getSize());
    }

    /**
     * The actual regression test. Fails today with NullPointerException
     * inside UpnpFile2.<init> at the unboxing of getSize().
     */
    @Test
    public void upnpFile2ConstructsEvenWhenResHasNoSize() throws Exception {
        DIDLContent content = new DIDLParser().parse(KODI_DIDL);
        Item item = content.getItems().get(0);
        Res res = item.getFirstResource();

        UpnpFile2 file = new UpnpFile2(
                item,
                "video/x-matroska",
                Uri.parse("upnp://0/0"),
                res.getValue(),
                null);

        assertEquals("Trespasses - S01E01 : Episode 1", file.getName());
        assertEquals(-1L, file.length());       // sentinel for unknown size
        assertFalse(file.isDirectory());
        assertTrue(file.isFile());
    }

    private static UpnpFile2 item(String title, String... resources) throws Exception {
        StringBuilder didl = new StringBuilder("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>" + title + "</dc:title>"
                + "<upnp:class>object.item.videoItem</upnp:class>");
        for (int i = 0; i < resources.length; i += 2) {
            didl.append("<res protocolInfo=\"http-get:*:").append(resources[i]).append(":*\">")
                    .append(resources[i + 1]).append("</res>");
        }
        Item item = new DIDLParser().parse(didl + "</item></DIDL-Lite>").getItems().get(0);
        return new UpnpFile2(item, resources[0], Uri.parse("upnp://1/0"), item.getFirstResource().getValue(), null);
    }

    @Test
    public void subtitleResourcesAreKeptWithTheirExtension() throws Exception {
        UpnpFile2 file = item("Movie",
                "video/x-matroska", "http://host/MediaItems/1.mkv",
                "text/srt", "http://host/Captions/1.srt",
                "application/x-subrip", "http://host/sub?id=2",
                "text/srt", "http://host/3.ASS",
                "text/plain", "http://host/4.vtt",
                "text/plain", "http://host/readme.txt",
                "image/jpeg", "http://host/AlbumArt/1.jpg");
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("http://host/Captions/1.srt", "srt");
        expected.put("http://host/sub?id=2", "srt");
        expected.put("http://host/3.ASS", "ass");
        expected.put("http://host/4.vtt", "vtt");
        assertEquals(expected, file.getSubtitles());
        assertEquals("http://host/MediaItems/1.mkv", file.getStreamingUri().toString());
    }

    @Test
    public void subtitlesAreLookedUpByStreamThenByItem() throws Exception {
        UpnpFile2 first = item("Movie", "video/mp4", "http://host/1.mp4", "text/srt", "http://host/1.srt");
        UpnpFile2 second = item("Movie", "video/mp4", "http://host/2.mp4", "text/srt", "http://host/2.srt");
        List<MetaFile2> files = Arrays.asList(new UpnpFile2("Folder", "9", Uri.parse("upnp://1/0")), first, second);
        assertEquals(second.getSubtitles(),
                UpnpFile2.findSubtitles(files, second.getUri(), Uri.parse("http://host/2.mp4")));
        assertEquals(first.getSubtitles(), UpnpFile2.findSubtitles(files, first.getUri(), first.getUri()));
        assertTrue(UpnpFile2.findSubtitles(files, Uri.parse("upnp://1/0/Other"), Uri.parse("http://host/3.mp4")).isEmpty());
        assertTrue(UpnpFile2.findSubtitles(null, first.getUri(), first.getUri()).isEmpty());
    }
}
