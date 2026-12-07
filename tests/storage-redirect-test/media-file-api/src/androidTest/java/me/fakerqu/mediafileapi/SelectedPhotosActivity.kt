package me.fakerqu.mediafileapi

import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.app.Activity

class SelectedPhotosActivity : Activity() {
  fun selectPhotos() =
      requestPermissions(arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VISUAL_USER_SELECTED), 1)
}
