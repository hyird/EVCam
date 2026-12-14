package io.github.hyird.evcam.domain.storage

import java.util.Locale

fun formatStorageBytes(bytes: Long): String = String.format(Locale.US, "%.1fGB", bytes / 1_073_741_824.0)
