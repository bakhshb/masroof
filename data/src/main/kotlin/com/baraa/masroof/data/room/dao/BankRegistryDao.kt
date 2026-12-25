package com.baraa.masroof.data.room.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import com.baraa.masroof.data.room.entity.BankRegistryEntity

@Dao
interface BankRegistryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: BankRegistryEntity): Long
}
