package com.github.rfdetoni.bjorm.nativesmoke;

import com.github.rfdetoni.bjorm.Id;
import com.github.rfdetoni.bjorm.Table;
import com.github.rfdetoni.bjorm.Version;
import java.util.UUID;

@Table("bjorm_native_rows")
public record NativeRow(@Id UUID id, String label, @Version int version) {}
