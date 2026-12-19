package com.audiobookshelf.app.player

import android.content.Context
import android.os.Bundle
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.utils.MediaConstants

/**
 * Media session that adds the browse media ID of the item playing to every playback state, so Android
 * Auto highlights it in browse lists (PLAYBACK_STATE_EXTRAS_KEY_MEDIA_ID). ExoPlayer's
 * MediaSessionConnector builds the playback state itself and has no hook for extra keys.
 */
class AutoMediaSession(context: Context, tag: String) : MediaSessionCompat(context, tag) {
  @Volatile var playingMediaId: String? = null

  override fun setPlaybackState(state: PlaybackStateCompat?) {
    val mediaId = playingMediaId
    if (state == null || mediaId == null) return super.setPlaybackState(state)
    val extras = Bundle(state.extras ?: Bundle.EMPTY)
    extras.putString(MediaConstants.PLAYBACK_STATE_EXTRAS_KEY_MEDIA_ID, mediaId)
    super.setPlaybackState(PlaybackStateCompat.Builder(state).setExtras(extras).build())
  }
}
