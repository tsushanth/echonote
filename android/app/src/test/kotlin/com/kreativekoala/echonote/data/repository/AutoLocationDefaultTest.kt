package com.kreativekoala.echonote.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLocationDefaultTest {
    @Test
    fun newInstallWithoutPermissionIsNotGeotagged() {
        assertFalse(SettingsRepository.resolveAutoLocation(stored = null, hasLocationPermission = false))
    }

    @Test
    fun existingUserWhoGrantedLocationKeepsPlaceNames() {
        assertTrue(SettingsRepository.resolveAutoLocation(stored = null, hasLocationPermission = true))
    }

    @Test
    fun storedChoiceAlwaysWins() {
        assertFalse(SettingsRepository.resolveAutoLocation(stored = false, hasLocationPermission = true))
        assertTrue(SettingsRepository.resolveAutoLocation(stored = true, hasLocationPermission = false))
    }
}
