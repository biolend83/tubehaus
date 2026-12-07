package app.tubehaus.engine

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/** #328: the Mixes, albums and playlists among a video's related items, and the page after them. */
class RelatedListsTest {
    @Test fun aRelatedPageKeepsMixesAlbumsAndPlaylistsApart() {
        val root = Json.parseToJsonElement(PAGE).at("onResponseReceivedEndpoints")
        val items = parseItems(root)
        assertEquals(listOf("WDZJPJV__bQ", "OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k", "RDPeonBmeFR8o", "RDGMEMQ1dJ7wXfLlqCjwV0xfSNbA", "PLexampleRelatedList0123456789abcd"), items.map { it.id })
        assertEquals("Beyoncé - Formation (Official Video)", (items[0] as Video).title)

        val album = items[1] as Playlist
        assertEquals(Playlist.Kind.ALBUM, album.kind)
        assertEquals("Lemonade", album.title)
        assertEquals("Beyoncé", album.author)
        assertEquals("13 songs", album.countText)
        assertEquals("", album.seed)

        // a Mix of a video and one of a genre: both start from the video YouTube names, and have no owner
        val mix = items[2] as Playlist
        assertEquals(Playlist.Kind.MIX, mix.kind)
        assertEquals("Mix - Beyoncé - Hold Up (Video)", mix.title)
        assertEquals("PeonBmeFR8o", mix.seed)
        assertEquals("", mix.author)
        val genre = items[3] as Playlist
        assertEquals(Playlist.Kind.MIX, genre.kind)
        assertEquals("OXWrjWDQh7Q", genre.seed)

        val list = items[4] as Playlist
        assertEquals(Playlist.Kind.PLAYLIST, list.kind)
        assertEquals("Some Channel", list.author)
        assertEquals("85 videos", list.countText)

        assertEquals("PAGE-3", continuationOf(root))
    }

    @Test fun theKindFollowsTheId() {
        assertEquals(Playlist.Kind.ALBUM, listKind("OLAK5uy_abc"))
        assertEquals(Playlist.Kind.ALBUM, listKind("MPREb_abc", "LOCKUP_CONTENT_TYPE_ALBUM"))
        assertEquals(Playlist.Kind.MIX, listKind("RDdQw4w9WgXcQ"))
        assertEquals(Playlist.Kind.MIX, listKind("RDEMENjbpvgLdYbcoTJt9iqLKg"))
        // YouTube Music's own playlists start with RD too
        assertEquals(Playlist.Kind.PLAYLIST, listKind("RDCLAK5uy_abc"))
        assertEquals(Playlist.Kind.PLAYLIST, listKind("PLabc", "LOCKUP_CONTENT_TYPE_PLAYLIST"))
        assertEquals(Playlist.Kind.PLAYLIST, listKind("PLabc", "LOCKUP_CONTENT_TYPE_PODCAST"))
    }

    @Test fun anOlderPlaylistRendererIsTypedToo() {
        val v = Json.parseToJsonElement("""{"playlistId":"RDdQw4w9WgXcQ","title":{"simpleText":"Mix - Rick Astley"},"navigationEndpoint":{"watchEndpoint":{"videoId":"dQw4w9WgXcQ"}}}""")
        val p = parseItem("playlistRenderer", v) as Playlist
        assertEquals(Playlist.Kind.MIX, p.kind)
        assertEquals("dQw4w9WgXcQ", p.seed)
    }

    private companion object {
        /** related items of PeonBmeFR8o as a continuation page brings them (next, 2026-12-06), taken from its first pages and cut down to what is read */
        const val PAGE = """{"onResponseReceivedEndpoints":[{"appendContinuationItemsAction":{"targetId":"watch-next-feed","continuationItems":[
        {"lockupViewModel":{"contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/WDZJPJV__bQ/hqdefault.jpg","width":336,"height":188}]},"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"4:48","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT","animationActivationTargetId":"WDZJPJV__bQ"}}]}}]}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"Beyoncé - Formation (Official Video)"},"image":{"decoratedAvatarViewModel":{"avatar":{"avatarViewModel":{"image":{"sources":[{"url":"https://yt3.ggpht.com/4UxYRy4fJ0Fo54TRPkw19_W6uCCnzTBSkzm75vGIiEObg4IgY5Ie1BIsNcflFNqofAjxEpTRcQ=s88-c-k-c0x00ffffff-no-rj","width":68,"height":68}]}}},"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"browseEndpoint":{"browseId":"UCuHzBCaKmtaLcRAOoazhCPA"}}}}}}},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Beyoncé"}}]},{"metadataParts":[{"text":{"content":"341M"}},{"text":{"content":"9y ago"}}]}],"delimiter":" "}}}},"contentId":"WDZJPJV__bQ","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"WDZJPJV__bQ","playlistId":"RDWDZJPJV__bQ","nofollow":true}}}}}}},
        {"lockupViewModel":{"contentImage":{"collectionThumbnailViewModel":{"primaryThumbnail":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i9.ytimg.com/s_p/OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k/maxresdefault.jpg","width":1200,"height":1200}]},"overlays":[{"thumbnailOverlayBadgeViewModel":{"thumbnailBadges":[{"thumbnailBadgeViewModel":{"text":"13 songs","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}],"position":"THUMBNAIL_OVERLAY_BADGE_POSITION_BOTTOM_END"}}]}}}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"Lemonade"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Beyoncé"}},{"text":{"content":"Album"}}]},{"metadataParts":[{"text":{"content":"View full playlist"}}]}],"delimiter":" • "}}}},"contentId":"OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k","contentType":"LOCKUP_CONTENT_TYPE_ALBUM","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"rN-ElZwUADQ","playlistId":"OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k"}}}}}}},
        {"lockupViewModel":{"contentImage":{"collectionThumbnailViewModel":{"primaryThumbnail":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/PeonBmeFR8o/hqdefault.jpg","width":336,"height":188}]},"overlays":[{"thumbnailOverlayBadgeViewModel":{"thumbnailBadges":[{"thumbnailBadgeViewModel":{"text":"Mix","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}],"position":"THUMBNAIL_OVERLAY_BADGE_POSITION_BOTTOM_END"}}]}}}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"Mix - Beyoncé - Hold Up (Video)"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Playlist"}}]}],"delimiter":" • "}}}},"contentId":"RDPeonBmeFR8o","contentType":"LOCKUP_CONTENT_TYPE_PLAYLIST","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"PeonBmeFR8o","playlistId":"RDPeonBmeFR8o"}}}}}}},
        {"lockupViewModel":{"contentImage":{"collectionThumbnailViewModel":{"primaryThumbnail":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/OXWrjWDQh7Q/hqdefault.jpg","width":336,"height":188}]},"overlays":[{"thumbnailOverlayBadgeViewModel":{"thumbnailBadges":[{"thumbnailBadgeViewModel":{"text":"Mix","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}],"position":"THUMBNAIL_OVERLAY_BADGE_POSITION_BOTTOM_END"}}]}}}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"Mix - Pop music"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Playlist"}}]}],"delimiter":" • "}}}},"contentId":"RDGMEMQ1dJ7wXfLlqCjwV0xfSNbA","contentType":"LOCKUP_CONTENT_TYPE_PLAYLIST","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"OXWrjWDQh7Q","playlistId":"RDGMEMQ1dJ7wXfLlqCjwV0xfSNbA"}}}}}}},
        {"lockupViewModel":{"contentImage":{"collectionThumbnailViewModel":{"primaryThumbnail":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg","width":336,"height":188}]},"overlays":[{"thumbnailOverlayBadgeViewModel":{"thumbnailBadges":[{"thumbnailBadgeViewModel":{"text":"85 videos","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}],"position":"THUMBNAIL_OVERLAY_BADGE_POSITION_BOTTOM_END"}}]}}}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"Some Playlist"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Some Channel"}},{"text":{"content":"Playlist"}}]},{"metadataParts":[{"text":{"content":"View full playlist"}}]}],"delimiter":" • "}}}},"contentId":"PLexampleRelatedList0123456789abcd","contentType":"LOCKUP_CONTENT_TYPE_PLAYLIST","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"dQw4w9WgXcQ","playlistId":"PLexampleRelatedList0123456789abcd"}}}}}}},
        {"continuationItemRenderer":{"trigger":"CONTINUATION_TRIGGER_ON_ITEM_SHOWN","continuationEndpoint":{"continuationCommand":{"token":"PAGE-3","request":"CONTINUATION_REQUEST_TYPE_WATCH_NEXT"}}}}
    ]}}]}"""
    }
}
