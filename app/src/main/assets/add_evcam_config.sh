#!/system/bin/sh
#
# EVCam 保活配置添加脚本（内置版）
# 用途：将 EVCam 添加到车机系统的服务启动列表和后台白名单
# 仅允许 UID 为 0 的 ADB shell 执行
#
# 基于 E5车友 原始脚本 v2.0
#

# ==================== 配置区域 ====================
PACKAGE_NAME="io.github.hyird.evcam"
ACTION_NAME="${PACKAGE_NAME}.action.KEEP_ALIVE"
EXPECTED_DEVICE="e245"
DEFAULT_CAR_USER="11"
TARGET_USER="$DEFAULT_CAR_USER"
BACKUP_DIR="/data/media/${DEFAULT_CAR_USER}/${PACKAGE_NAME}/backup"
RESTORE_SELINUX=0

# 文件路径
LIFECTL_FILE="/system/etc/geely_lifectl_start_list.xml"
WHITELIST_FILE="/system/etc/ecarx_str_policies.xml"
BGMS_FILE="/vendor/etc/bgms_config.xml"

# ==================== 工具函数 ====================

print_info() {
    echo "[INFO] $1"
}

print_success() {
    echo "[OK] $1"
}

print_warning() {
    echo "[WARN] $1"
}

print_error() {
    echo "[ERROR] $1"
}

print_step() {
    echo ""
    echo "===== $1 ====="
}

cleanup_environment() {
    if [ "$RESTORE_SELINUX" = "1" ]; then
        setenforce 1 2>/dev/null
        if [ "$(getenforce 2>/dev/null)" = "Enforcing" ]; then
            print_info "已恢复 SELinux 为 Enforcing 模式"
        else
            print_warning "尝试恢复 SELinux Enforcing 未成功"
        fi
    fi
}

trap cleanup_environment EXIT

is_pkg_installed_for_user() {
    candidate_user="$1"
    case "$candidate_user" in
        ''|*[!0-9]*) return 1 ;;
    esac
    if pm path --user "$candidate_user" "$PACKAGE_NAME" >/dev/null 2>&1; then
        return 0
    fi
    [ -d "/data/user/${candidate_user}/${PACKAGE_NAME}" ]
}

resolve_target_user() {
    current_user=$(am get-current-user 2>/dev/null | tr -d '[:space:]')
    if [ -n "$current_user" ] && [ "$current_user" != "0" ] && is_pkg_installed_for_user "$current_user"; then
        TARGET_USER="$current_user"
    elif is_pkg_installed_for_user "$DEFAULT_CAR_USER"; then
        TARGET_USER="$DEFAULT_CAR_USER"
    else
        detected=""
        for user_dir in /data/user/*; do
            u=$(basename "$user_dir" 2>/dev/null)
            if [ "$u" != "0" ] && is_pkg_installed_for_user "$u"; then
                detected="$u"
                break
            fi
        done
        if [ -n "$detected" ]; then
            TARGET_USER="$detected"
        elif [ -n "$current_user" ] && is_pkg_installed_for_user "$current_user"; then
            TARGET_USER="$current_user"
        else
            TARGET_USER="$DEFAULT_CAR_USER"
        fi
    fi
    BACKUP_DIR="/data/media/${TARGET_USER}/${PACKAGE_NAME}/backup"
    print_info "目标车机 Android 用户 ID: $TARGET_USER"
}

# 检查 lifectl 中已有 EVCam 条目是否与期望的 action 和 user 完全一致
lifectl_matches_expected() {
    awk -v pkg="$PACKAGE_NAME" -v expected_action="$ACTION_NAME" -v expected_user="$TARGET_USER" '
        BEGIN { in_block = 0; found = 0; ok = 1 }
        index($0, "<service") && index($0, "\"" pkg "\"") {
            in_block = 1
            found++
            action_ok = 0
            user_ok = 0
        }
        in_block {
            if (index($0, "<action>" expected_action "</action>")) action_ok = 1
            if (index($0, "<user>" expected_user "</user>")) user_ok = 1
            if (index($0, "</service>")) {
                if (!action_ok || !user_ok) ok = 0
                in_block = 0
            }
        }
        END {
            if (in_block || found != 1 || !ok) exit 1
            exit 0
        }
    ' "$1"
}

# 移除旧的 EVCam service 块（含紧邻注释），随后在 </services> 前插入最新契约
rewrite_lifectl_file() {
    src_file="$1"
    dst_file="$2"
    awk -v pkg="$PACKAGE_NAME" -v action="$ACTION_NAME" -v user="$TARGET_USER" '
        /<!--[[:space:]]*EVCam 保活配置[[:space:]]*-->/ { next }
        index($0, "<service") && index($0, "\"" pkg "\"") { skip = 1; next }
        skip {
            if (index($0, "</service>")) skip = 0
            next
        }
        /<\/services>/ {
            print "    <!-- EVCam 保活配置 -->"
            print "    <service name=\"" pkg "\">"
            print "        <action>" action "</action>"
            print "        <stage>2</stage>"
            print "        <user>" user "</user>"
            print "        <sticky>true</sticky>"
            print "    </service>"
        }
        { print }
    ' "$src_file" > "$dst_file"
}

# ==================== 步骤 1：检查设备型号 ====================

check_device_model() {
    print_step "步骤 1/5：检查设备型号与目标用户"

    DEVICE_PRODUCT=$(getprop ro.product.device 2>/dev/null)
    DEVICE_MODEL=$(getprop ro.product.model 2>/dev/null)
    DEVICE_NAME=$(getprop ro.product.name 2>/dev/null)
    BUILD_PRODUCT=$(getprop ro.build.product 2>/dev/null)

    print_info "设备信息："
    print_info "  ro.product.device: $DEVICE_PRODUCT"
    print_info "  ro.product.model: $DEVICE_MODEL"
    print_info "  ro.product.name: $DEVICE_NAME"
    print_info "  ro.build.product: $BUILD_PRODUCT"

    if echo "$DEVICE_PRODUCT $DEVICE_MODEL $DEVICE_NAME $BUILD_PRODUCT" | grep -qi "$EXPECTED_DEVICE"; then
        print_success "设备型号匹配：检测到 E245 设备"
        resolve_target_user
        return 0
    else
        print_error "设备型号不匹配！"
        print_error "期望：包含 '$EXPECTED_DEVICE'"
        print_error "实际：$DEVICE_PRODUCT / $DEVICE_MODEL / $DEVICE_NAME"
        return 1
    fi
}

# ==================== 步骤 2：检查写入权限 ====================

check_write_permission() {
    print_step "步骤 2/5：检查 system 和 vendor 分区写入权限"

    if ! SHELL_UID=$(id -u 2>/dev/null) || [ "$SHELL_UID" != "0" ]; then
        print_error "需要 ADB shell 具有 root 权限（UID 0），当前 UID 为 ${SHELL_UID:-未知}"
        return 1
    fi
    print_success "已确认 ADB shell 具有 root 权限（UID 0）"

    SELINUX_STATUS=$(getenforce 2>/dev/null)
    print_info "当前 SELinux 状态: $SELINUX_STATUS"
    if [ "$SELINUX_STATUS" = "Enforcing" ]; then
        setenforce 0 2>/dev/null
        NEW_STATUS=$(getenforce 2>/dev/null)
        if [ "$NEW_STATUS" = "Permissive" ]; then
            RESTORE_SELINUX=1
            print_success "SELinux 已临时设为 Permissive（脚本退出时自动恢复）"
        else
            print_warning "SELinux 设置失败，后续操作可能受 SELinux 拦截"
        fi
    else
        print_info "SELinux 已处于非 Enforcing 状态，无需修改"
    fi

    print_info "尝试 remount system/vendor 分区..."
    if [ -x /system/bin/remount ]; then
        print_info "调用 /system/bin/remount ..."
        /system/bin/remount 2>/dev/null
    fi

    mount -o remount,rw / 2>/dev/null
    mount -o remount,rw /system 2>/dev/null

    TEST_FILE="/system/.evcam_write_test_$$"
    if touch "$TEST_FILE" 2>/dev/null; then
        rm -f "$TEST_FILE" 2>/dev/null
        print_success "system 分区可写"
    else
        print_error "system 分区不可写！"
        print_error "请先在 PC 端执行以下命令后再重试："
        print_error "  adb root && adb remount"
        return 1
    fi

    mount -o remount,rw /vendor 2>/dev/null

    TEST_FILE="/vendor/.evcam_write_test_$$"
    if touch "$TEST_FILE" 2>/dev/null; then
        rm -f "$TEST_FILE" 2>/dev/null
        print_success "vendor 分区可写"
    else
        print_error "vendor 分区不可写！"
        print_error "请先在 PC 端执行以下命令后再重试："
        print_error "  adb root && adb remount"
        return 1
    fi

    return 0
}

# 只读扫描，按行号倒序输出缺项，方便 sed 插入时保持前面的行号不变。
bgms_missing() {
    awk -v pkg="$PACKAGE_NAME" '
        {
            prefix = ""
            line = $0
            while (comment || index(line, "<!--")) {
                if (!comment) {
                    prefix = prefix substr(line, 1, index(line, "<!--") - 1)
                    line = substr(line, index(line, "<!--") + 4)
                    comment = 1
                }
                endpos = index(line, "-->")
                if (!endpos) { line = ""; break }
                line = substr(line, endpos + 3)
                comment = 0
            }
            line = prefix line
            gsub(/[[:space:]]/, "", line)
            if (line ~ /^<arrayname="(whitelist|active_throttle_whitelist|strwhitelist)">$/) {
                if (name != "") exit 1
                split(line, parts, "\"")
                name = parts[2]
                if (++seen[name] > 1) exit 1
                content = ""
            } else if (name != "") {
                if (line == "</array>") {
                    if (!index(content, "<pkg>" pkg "</pkg>")) missing = NR ":" name " " missing
                    name = ""
                } else if (line ~ /<array|<\/array>/) {
                    exit 1
                } else {
                    content = content line
                }
            }
        }
        END {
            if (comment || name != "" || !seen["whitelist"] || !seen["strwhitelist"]) exit 1
            print missing
        }
    ' "$1"
}

verify_bgms() {
    if ! pending=$(bgms_missing "$1") || [ -n "$pending" ]; then
        print_error "BGMS 数组格式异常或仍缺少 $PACKAGE_NAME $pending"
        return 1
    fi
}

# ==================== 步骤 3：检查文件格式 ====================

check_file_format() {
    print_step "步骤 3/5：检查配置文件格式"

    ALL_EXIST=1

    # ========== 检查 geely_lifectl_start_list.xml ==========
    print_info "检查 $LIFECTL_FILE ..."

    if [ ! -f "$LIFECTL_FILE" ]; then
        print_error "文件不存在：$LIFECTL_FILE"
        return 1
    fi

    if ! grep -q "<services>" "$LIFECTL_FILE" || ! grep -q "</services>" "$LIFECTL_FILE"; then
        print_error "文件格式异常：未找到完整的 <services>...</services> 标签"
        return 1
    fi

    if grep -q "$PACKAGE_NAME" "$LIFECTL_FILE"; then
        if lifectl_matches_expected "$LIFECTL_FILE"; then
            print_warning "[$LIFECTL_FILE] 已包含匹配的 $PACKAGE_NAME (user=$TARGET_USER)，将跳过"
            LIFECTL_ALREADY_EXISTS=1
        else
            print_warning "[$LIFECTL_FILE] 已有旧版或不匹配的 $PACKAGE_NAME 条目，将自动修正为 user=$TARGET_USER"
            LIFECTL_ALREADY_EXISTS=0
            ALL_EXIST=0
        fi
    else
        print_success "[$LIFECTL_FILE] 格式正确，可以添加 (user=$TARGET_USER)"
        LIFECTL_ALREADY_EXISTS=0
        ALL_EXIST=0
    fi

    # ========== 检查 ecarx_str_policies.xml ==========
    print_info "检查 $WHITELIST_FILE ..."

    if [ ! -f "$WHITELIST_FILE" ]; then
        print_error "文件不存在：$WHITELIST_FILE"
        return 1
    fi

    if ! grep -q "<whitelist>" "$WHITELIST_FILE" || ! grep -q "</whitelist>" "$WHITELIST_FILE"; then
        print_error "文件格式异常：未找到完整的 <whitelist>...</whitelist> 标签"
        return 1
    fi

    if grep -q "$PACKAGE_NAME" "$WHITELIST_FILE"; then
        print_warning "[$WHITELIST_FILE] 已包含 $PACKAGE_NAME，将跳过"
        WHITELIST_ALREADY_EXISTS=1
    else
        print_success "[$WHITELIST_FILE] 格式正确，可以添加"
        WHITELIST_ALREADY_EXISTS=0
        ALL_EXIST=0
    fi

    # ========== 检查 bgms_config.xml ==========
    print_info "检查 $BGMS_FILE ..."

    if [ ! -f "$BGMS_FILE" ]; then
        print_error "文件不存在：$BGMS_FILE"
        return 1
    fi

    if ! BGMS_MISSING=$(bgms_missing "$BGMS_FILE"); then
        print_error "BGMS 白名单数组缺失或格式异常"
        return 1
    fi
    if [ -z "$BGMS_MISSING" ]; then
        print_info "BGMS 各白名单均已包含 $PACKAGE_NAME，跳过"
    else
        print_info "BGMS 待补充（行号及数组名） $BGMS_MISSING"
        ALL_EXIST=0
    fi

    if [ "$ALL_EXIST" = "1" ]; then
        print_warning "所有文件都已包含正确的 $PACKAGE_NAME 配置"
        print_warning "无需修改，脚本将退出"
        return 2
    fi

    return 0
}

# ==================== 步骤 4：备份并修改文件 ====================

modify_files() {
    print_step "步骤 4/5：备份并修改配置文件"

    TIMESTAMP=$(date +%Y%m%d_%H%M%S)

    if [ ! -d "$BACKUP_DIR" ]; then
        mkdir -p "$BACKUP_DIR"
        if [ $? -ne 0 ]; then
            print_error "创建备份目录失败：$BACKUP_DIR"
            return 1
        fi
    fi
    print_info "备份目录：$BACKUP_DIR"

    # ========== 修改 geely_lifectl_start_list.xml ==========
    if [ "$LIFECTL_ALREADY_EXISTS" = "0" ]; then
        print_info "备份 $LIFECTL_FILE ..."
        LIFECTL_BACKUP="${BACKUP_DIR}/geely_lifectl_start_list.xml.bak.${TIMESTAMP}"
        cp "$LIFECTL_FILE" "$LIFECTL_BACKUP"
        if [ $? -ne 0 ]; then
            print_error "备份失败！"
            return 1
        fi
        print_success "已备份到 $LIFECTL_BACKUP"

        print_info "写入 EVCam 服务启动配置 (action=$ACTION_NAME, user=$TARGET_USER)..."
        TEMP_FILE="${LIFECTL_FILE}.tmp"
        rewrite_lifectl_file "$LIFECTL_FILE" "$TEMP_FILE"

        if [ $? -eq 0 ] && [ -s "$TEMP_FILE" ] && grep -q '<services>' "$TEMP_FILE" && grep -q '</services>' "$TEMP_FILE" && lifectl_matches_expected "$TEMP_FILE"; then
            mv "$TEMP_FILE" "$LIFECTL_FILE"
            chmod 644 "$LIFECTL_FILE"
            sync
            print_success "已修改 $LIFECTL_FILE"
        else
            print_error "修改 $LIFECTL_FILE 失败！输出文件验证未通过"
            rm -f "$TEMP_FILE"
            cp "$LIFECTL_BACKUP" "$LIFECTL_FILE"
            sync
            return 1
        fi
    else
        print_info "跳过 $LIFECTL_FILE（已存在匹配配置）"
    fi

    # ========== 修改 ecarx_str_policies.xml ==========
    if [ "$WHITELIST_ALREADY_EXISTS" = "0" ]; then
        print_info "备份 $WHITELIST_FILE ..."
        WHITELIST_BACKUP="${BACKUP_DIR}/ecarx_str_policies.xml.bak.${TIMESTAMP}"
        cp "$WHITELIST_FILE" "$WHITELIST_BACKUP"
        if [ $? -ne 0 ]; then
            print_error "备份失败！"
            return 1
        fi
        print_success "已备份到 $WHITELIST_BACKUP"

        print_info "添加 EVCam 到白名单..."
        TEMP_FILE="${WHITELIST_FILE}.tmp"

        awk -v pkg="$PACKAGE_NAME" '
        /<\/whitelist>/ {
            print "            <!-- EVCam 保活配置 -->"
            print "            <item package=\"" pkg "\" />"
        }
        { print }
        ' "$WHITELIST_FILE" > "$TEMP_FILE"

        if [ $? -eq 0 ] && [ -s "$TEMP_FILE" ] && grep -q '<whitelist>' "$TEMP_FILE" && grep -q '</whitelist>' "$TEMP_FILE" && grep -q "$PACKAGE_NAME" "$TEMP_FILE"; then
            mv "$TEMP_FILE" "$WHITELIST_FILE"
            chmod 644 "$WHITELIST_FILE"
            sync
            print_success "已修改 $WHITELIST_FILE"
        else
            print_error "修改 $WHITELIST_FILE 失败！输出文件验证未通过"
            rm -f "$TEMP_FILE"
            cp "$WHITELIST_BACKUP" "$WHITELIST_FILE"
            sync
            return 1
        fi
    else
        print_info "跳过 $WHITELIST_FILE（已存在配置）"
    fi

    # ========== 修改 bgms_config.xml ==========
    if [ -n "$BGMS_MISSING" ]; then
        print_info "备份 $BGMS_FILE ..."
        BGMS_BACKUP="${BACKUP_DIR}/bgms_config.xml.bak.${TIMESTAMP}"
        cp "$BGMS_FILE" "$BGMS_BACKUP"
        if [ $? -ne 0 ]; then
            print_error "备份失败！"
            return 1
        fi
        print_success "已备份到 $BGMS_BACKUP"

        TEMP_FILE="${BGMS_FILE}.tmp"
        cp "$BGMS_FILE" "$TEMP_FILE" || return 1
        BGMS_MODIFY_OK=1

        if ! BGMS_MISSING=$(bgms_missing "$TEMP_FILE"); then
            rm -f "$TEMP_FILE"
            return 1
        fi
        for entry in $BGMS_MISSING; do
            CLOSE_LINE=${entry%%:*}
            ARRAY_NAME=${entry#*:}
            TEMP_FILE2="${TEMP_FILE}.2"
            sed "${CLOSE_LINE}i\\
    <!-- EVCam 保活配置 -->\\
    <pkg>${PACKAGE_NAME}</pkg>" "$TEMP_FILE" > "$TEMP_FILE2"

            if [ $? -ne 0 ] || [ ! -s "$TEMP_FILE2" ]; then
                print_error "sed 插入 ${ARRAY_NAME} 失败"
                rm -f "$TEMP_FILE2"
                BGMS_MODIFY_OK=0
                break
            fi

            mv "$TEMP_FILE2" "$TEMP_FILE"
            print_info "  已插入到 ${ARRAY_NAME}"
        done

        if [ "$BGMS_MODIFY_OK" = "1" ]; then
            if ! grep -q '<device' "$TEMP_FILE"; then
                print_error "输出文件不包含有效 XML（可能为 NULL 字节填充）"
                BGMS_MODIFY_OK=0
            fi
            if ! grep -q '</device>' "$TEMP_FILE"; then
                print_error "输出文件缺少 </device> 闭合标签"
                BGMS_MODIFY_OK=0
            fi
            if ! grep -q 'com.geely.avm_app' "$TEMP_FILE"; then
                print_error "关键条目 com.geely.avm_app 丢失！中止操作以保护全景影像功能"
                BGMS_MODIFY_OK=0
            fi
            verify_bgms "$TEMP_FILE" || BGMS_MODIFY_OK=0
            ORIG_SIZE=$(wc -c < "$BGMS_FILE" | tr -d ' ')
            NEW_SIZE=$(wc -c < "$TEMP_FILE" | tr -d ' ')
            if [ "$NEW_SIZE" -lt "$ORIG_SIZE" ]; then
                print_error "输出文件 (${NEW_SIZE}B) 小于原文件 (${ORIG_SIZE}B)，数据可能损坏"
                BGMS_MODIFY_OK=0
            fi
        fi

        if [ "$BGMS_MODIFY_OK" = "1" ]; then
            mv "$TEMP_FILE" "$BGMS_FILE"
            chmod 644 "$BGMS_FILE"
            sync
            print_success "已修改 $BGMS_FILE"
        else
            print_error "修改 $BGMS_FILE 失败！正在恢复备份..."
            rm -f "$TEMP_FILE" "${TEMP_FILE}.2"
            cp "$BGMS_BACKUP" "$BGMS_FILE"
            chmod 644 "$BGMS_FILE"
            sync
            return 1
        fi
    else
        print_info "跳过 $BGMS_FILE（已存在配置）"
    fi

    sync
    return 0
}

# ==================== 步骤 5：验证修改结果 ====================

verify_modifications() {
    print_step "步骤 5/5：验证修改结果"

    VERIFY_FAILED=0

    print_info "验证 $LIFECTL_FILE ..."
    if ! grep -q "<services>" "$LIFECTL_FILE" || ! grep -q "</services>" "$LIFECTL_FILE"; then
        print_error "XML 结构损坏：缺少 <services> 标签"
        VERIFY_FAILED=1
    fi
    if lifectl_matches_expected "$LIFECTL_FILE"; then
        print_success "已确认包含匹配的 $PACKAGE_NAME (action=$ACTION_NAME, user=$TARGET_USER)"
    else
        print_error "未找到匹配的 $PACKAGE_NAME (user=$TARGET_USER)，添加可能失败"
        VERIFY_FAILED=1
    fi
    OPEN_TAGS=$(grep -o "<service " "$LIFECTL_FILE" | wc -l)
    CLOSE_TAGS=$(grep -o "</service>" "$LIFECTL_FILE" | wc -l)
    if [ "$OPEN_TAGS" != "$CLOSE_TAGS" ]; then
        print_error "XML 标签不配对：<service>=$OPEN_TAGS, </service>=$CLOSE_TAGS"
        VERIFY_FAILED=1
    else
        print_success "XML 标签配对正确"
    fi

    echo ""

    print_info "验证 $WHITELIST_FILE ..."
    if ! grep -q "<whitelist>" "$WHITELIST_FILE" || ! grep -q "</whitelist>" "$WHITELIST_FILE"; then
        print_error "XML 结构损坏：缺少 <whitelist> 标签"
        VERIFY_FAILED=1
    fi
    if grep -q "$PACKAGE_NAME" "$WHITELIST_FILE"; then
        print_success "已确认包含 $PACKAGE_NAME"
    else
        print_error "未找到 $PACKAGE_NAME，添加可能失败"
        VERIFY_FAILED=1
    fi

    echo ""

    print_info "验证 $BGMS_FILE ..."
    if verify_bgms "$BGMS_FILE"; then
        print_success "BGMS 各白名单均已包含 $PACKAGE_NAME"
    else
        VERIFY_FAILED=1
    fi

    echo ""

    if [ "$VERIFY_FAILED" = "1" ]; then
        print_error "验证失败！备份文件位于 $BACKUP_DIR/"
        return 1
    fi

    return 0
}

main() {
    echo ""
    echo "=============================================="
    echo "  EVCam 车机白名单配置脚本"
    echo "  目标包名: $PACKAGE_NAME"
    echo "=============================================="
    echo ""
    echo "将修改以下文件："
    echo "  1. $LIFECTL_FILE (服务启动列表)"
    echo "  2. $WHITELIST_FILE (Ecarx STR白名单)"
    echo "  3. $BGMS_FILE (BGMS后台白名单)"
    echo ""

    check_device_model || exit 1
    check_write_permission || exit 1

    check_file_format
    RESULT=$?
    if [ $RESULT -eq 1 ]; then
        exit 1
    elif [ $RESULT -eq 2 ]; then
        exit 0
    fi

    modify_files || {
        print_error "修改失败！"
        exit 1
    }

    verify_modifications || {
        print_error "验证失败！"
        exit 1
    }

    echo ""
    echo "=============================================="
    print_success "配置添加完成！"
    echo "=============================================="
    echo ""
    print_info "已修改的文件："
    print_info "  1. $LIFECTL_FILE (user=$TARGET_USER)"
    print_info "  2. $WHITELIST_FILE"
    print_info "  3. $BGMS_FILE (BGMS 白名单)"
    echo ""
    print_info "备份文件位置：$BACKUP_DIR/"
    print_info "请重启车机使配置生效"
    echo ""
}

main "$@"
