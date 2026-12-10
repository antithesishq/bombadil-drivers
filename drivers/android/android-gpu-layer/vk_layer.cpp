#define VK_NO_PROTOTYPES
#include <pthread.h>
#include <string.h>
#include <vulkan/vk_layer.h>
#include <vulkan/vulkan.h>

#include "bombadil_gpu_ipc.h"

#define BOMBADIL_VK_EXPORT __attribute__((visibility("default")))

namespace {

constexpr const char* kLayerName = "VK_LAYER_bombadil";

constexpr VkLayerProperties kLayerProperties = {
    "VK_LAYER_bombadil",
    VK_MAKE_API_VERSION(0, 1, 3, 0),
    1,
    "Bombadil Vulkan frame instrumentation layer",
};

bombadil::GpuIpcServer g_ipc = {
    "vk",
    "vulkan",
    PTHREAD_MUTEX_INITIALIZER,
    0,
    -1,
    0,
    0,
};

inline void* dispatch_key(void* handle) {
    return handle ? *reinterpret_cast<void**>(handle) : nullptr;
}

constexpr size_t kMaxEntries = 64;

struct InstanceEntry {
    void* key;
    VkInstance instance;
    PFN_vkGetInstanceProcAddr next_gipa;
    PFN_vkDestroyInstance next_destroy;
};

struct DeviceEntry {
    void* key;
    VkDevice device;
    PFN_vkGetDeviceProcAddr next_gdpa;
    PFN_vkDestroyDevice next_destroy;
    PFN_vkQueuePresentKHR next_queue_present;
};

pthread_mutex_t g_table_mu = PTHREAD_MUTEX_INITIALIZER;
InstanceEntry g_instances[kMaxEntries] = {};
DeviceEntry g_devices[kMaxEntries] = {};

void put_instance(VkInstance instance, PFN_vkGetInstanceProcAddr next_gipa,
                  PFN_vkDestroyInstance next_destroy) {
    void* key = dispatch_key(instance);
    if (!key) return;
    pthread_mutex_lock(&g_table_mu);
    size_t free_idx = kMaxEntries;
    for (size_t i = 0; i < kMaxEntries; ++i) {
        if (g_instances[i].key == key) {
            g_instances[i] = {key, instance, next_gipa, next_destroy};
            pthread_mutex_unlock(&g_table_mu);
            return;
        }
        if (g_instances[i].key == nullptr && free_idx == kMaxEntries) {
            free_idx = i;
        }
    }
    if (free_idx < kMaxEntries) {
        g_instances[free_idx] = {key, instance, next_gipa, next_destroy};
    }
    pthread_mutex_unlock(&g_table_mu);
}

bool get_instance(void* handle, InstanceEntry* out) {
    void* key = dispatch_key(handle);
    if (!key) return false;
    pthread_mutex_lock(&g_table_mu);
    for (size_t i = 0; i < kMaxEntries; ++i) {
        if (g_instances[i].key == key) {
            *out = g_instances[i];
            pthread_mutex_unlock(&g_table_mu);
            return true;
        }
    }
    pthread_mutex_unlock(&g_table_mu);
    return false;
}

bool remove_instance(VkInstance instance, InstanceEntry* out) {
    void* key = dispatch_key(instance);
    if (!key) return false;
    pthread_mutex_lock(&g_table_mu);
    for (size_t i = 0; i < kMaxEntries; ++i) {
        if (g_instances[i].key == key) {
            if (out) *out = g_instances[i];
            g_instances[i] = {};
            pthread_mutex_unlock(&g_table_mu);
            return true;
        }
    }
    pthread_mutex_unlock(&g_table_mu);
    return false;
}

void put_device(VkDevice device, PFN_vkGetDeviceProcAddr next_gdpa,
                PFN_vkDestroyDevice next_destroy,
                PFN_vkQueuePresentKHR next_queue_present) {
    void* key = dispatch_key(device);
    if (!key) return;
    pthread_mutex_lock(&g_table_mu);
    size_t free_idx = kMaxEntries;
    for (size_t i = 0; i < kMaxEntries; ++i) {
        if (g_devices[i].key == key) {
            g_devices[i] = {key, device, next_gdpa, next_destroy,
                            next_queue_present};
            pthread_mutex_unlock(&g_table_mu);
            return;
        }
        if (g_devices[i].key == nullptr && free_idx == kMaxEntries) {
            free_idx = i;
        }
    }
    if (free_idx < kMaxEntries) {
        g_devices[free_idx] = {key, device, next_gdpa, next_destroy,
                               next_queue_present};
    }
    pthread_mutex_unlock(&g_table_mu);
}

bool get_device(void* handle, DeviceEntry* out) {
    void* key = dispatch_key(handle);
    if (!key) return false;
    pthread_mutex_lock(&g_table_mu);
    for (size_t i = 0; i < kMaxEntries; ++i) {
        if (g_devices[i].key == key) {
            *out = g_devices[i];
            pthread_mutex_unlock(&g_table_mu);
            return true;
        }
    }
    pthread_mutex_unlock(&g_table_mu);
    return false;
}

bool remove_device(VkDevice device, DeviceEntry* out) {
    void* key = dispatch_key(device);
    if (!key) return false;
    pthread_mutex_lock(&g_table_mu);
    for (size_t i = 0; i < kMaxEntries; ++i) {
        if (g_devices[i].key == key) {
            if (out) *out = g_devices[i];
            g_devices[i] = {};
            pthread_mutex_unlock(&g_table_mu);
            return true;
        }
    }
    pthread_mutex_unlock(&g_table_mu);
    return false;
}

VkLayerInstanceCreateInfo* find_instance_link_info(
    const VkInstanceCreateInfo* pCreateInfo) {
    auto* info = const_cast<VkLayerInstanceCreateInfo*>(
        reinterpret_cast<const VkLayerInstanceCreateInfo*>(pCreateInfo->pNext));
    while (info != nullptr) {
        if (info->sType == VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO &&
            info->function == VK_LAYER_LINK_INFO) {
            return info;
        }
        info = const_cast<VkLayerInstanceCreateInfo*>(
            reinterpret_cast<const VkLayerInstanceCreateInfo*>(info->pNext));
    }
    return nullptr;
}

VkLayerDeviceCreateInfo* find_device_link_info(
    const VkDeviceCreateInfo* pCreateInfo) {
    auto* info = const_cast<VkLayerDeviceCreateInfo*>(
        reinterpret_cast<const VkLayerDeviceCreateInfo*>(pCreateInfo->pNext));
    while (info != nullptr) {
        if (info->sType == VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO &&
            info->function == VK_LAYER_LINK_INFO) {
            return info;
        }
        info = const_cast<VkLayerDeviceCreateInfo*>(
            reinterpret_cast<const VkLayerDeviceCreateInfo*>(info->pNext));
    }
    return nullptr;
}

VkResult enumerate_layer_properties(uint32_t* pPropertyCount,
                                    VkLayerProperties* pProperties) {
    if (pPropertyCount == nullptr) {
        return VK_SUCCESS;
    }
    if (pProperties == nullptr) {
        *pPropertyCount = 1;
        return VK_SUCCESS;
    }
    if (*pPropertyCount == 0) {
        return VK_INCOMPLETE;
    }
    *pPropertyCount = 1;
    pProperties[0] = kLayerProperties;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL hook_vkQueuePresentKHR(
    VkQueue queue, const VkPresentInfoKHR* pPresentInfo) {
    DeviceEntry entry = {};
    if (!get_device(queue, &entry)) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    PFN_vkQueuePresentKHR next_present = entry.next_queue_present;
    if (next_present == nullptr && entry.next_gdpa != nullptr) {
        next_present = reinterpret_cast<PFN_vkQueuePresentKHR>(
            entry.next_gdpa(entry.device, "vkQueuePresentKHR"));
    }
    if (next_present == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    VkResult res = next_present(queue, pPresentInfo);
    if (res == VK_SUCCESS || res == VK_SUBOPTIMAL_KHR) {
        g_ipc.notify_frame();
    }
    return res;
}

}  // namespace

extern "C" {

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateInstanceLayerProperties(uint32_t* pPropertyCount,
                                   VkLayerProperties* pProperties) {
    return enumerate_layer_properties(pPropertyCount, pProperties);
}

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateDeviceLayerProperties(VkPhysicalDevice /*physicalDevice*/,
                                 uint32_t* pPropertyCount,
                                 VkLayerProperties* pProperties) {
    return enumerate_layer_properties(pPropertyCount, pProperties);
}

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateInstanceExtensionProperties(const char* pLayerName,
                                       uint32_t* pPropertyCount,
                                       VkExtensionProperties* /*pProperties*/) {
    if (pLayerName != nullptr && strcmp(pLayerName, kLayerName) == 0) {
        if (pPropertyCount != nullptr) {
            *pPropertyCount = 0;
        }
        return VK_SUCCESS;
    }
    return VK_ERROR_LAYER_NOT_PRESENT;
}

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkEnumerateDeviceExtensionProperties(VkPhysicalDevice physicalDevice,
                                     const char* pLayerName,
                                     uint32_t* pPropertyCount,
                                     VkExtensionProperties* pProperties) {
    if (pLayerName != nullptr && strcmp(pLayerName, kLayerName) == 0) {
        if (pPropertyCount != nullptr) {
            *pPropertyCount = 0;
        }
        return VK_SUCCESS;
    }
    if (physicalDevice != VK_NULL_HANDLE) {
        InstanceEntry entry = {};
        if (get_instance(physicalDevice, &entry) && entry.next_gipa != nullptr) {
            auto next_enum =
                reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(
                    entry.next_gipa(entry.instance,
                                    "vkEnumerateDeviceExtensionProperties"));
            if (next_enum != nullptr) {
                return next_enum(physicalDevice, pLayerName, pPropertyCount,
                                 pProperties);
            }
        }
    }
    return VK_ERROR_LAYER_NOT_PRESENT;
}

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkCreateInstance(const VkInstanceCreateInfo* pCreateInfo,
                 const VkAllocationCallbacks* pAllocator,
                 VkInstance* pInstance) {
    g_ipc.ensure_started();

    VkLayerInstanceCreateInfo* chain_info = find_instance_link_info(pCreateInfo);
    if (chain_info == nullptr || chain_info->u.pLayerInfo == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    PFN_vkGetInstanceProcAddr next_gipa =
        chain_info->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    chain_info->u.pLayerInfo = chain_info->u.pLayerInfo->pNext;

    if (next_gipa == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    auto next_create = reinterpret_cast<PFN_vkCreateInstance>(
        next_gipa(VK_NULL_HANDLE, "vkCreateInstance"));
    if (next_create == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    VkResult res = next_create(pCreateInfo, pAllocator, pInstance);
    if (res != VK_SUCCESS) {
        return res;
    }

    auto next_destroy = reinterpret_cast<PFN_vkDestroyInstance>(
        next_gipa(*pInstance, "vkDestroyInstance"));
    put_instance(*pInstance, next_gipa, next_destroy);
    return res;
}

BOMBADIL_VK_EXPORT VKAPI_ATTR void VKAPI_CALL
vkDestroyInstance(VkInstance instance,
                  const VkAllocationCallbacks* pAllocator) {
    if (instance == VK_NULL_HANDLE) return;
    InstanceEntry entry = {};
    if (remove_instance(instance, &entry) && entry.next_destroy != nullptr) {
        entry.next_destroy(instance, pAllocator);
    }
}

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkCreateDevice(VkPhysicalDevice physicalDevice,
               const VkDeviceCreateInfo* pCreateInfo,
               const VkAllocationCallbacks* pAllocator, VkDevice* pDevice) {
    g_ipc.ensure_started();

    VkLayerDeviceCreateInfo* chain_info = find_device_link_info(pCreateInfo);
    if (chain_info == nullptr || chain_info->u.pLayerInfo == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    PFN_vkGetInstanceProcAddr next_gipa =
        chain_info->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr next_gdpa =
        chain_info->u.pLayerInfo->pfnNextGetDeviceProcAddr;
    chain_info->u.pLayerInfo = chain_info->u.pLayerInfo->pNext;

    if (next_gipa == nullptr || next_gdpa == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    VkInstance instance = VK_NULL_HANDLE;
    InstanceEntry inst_entry = {};
    if (get_instance(physicalDevice, &inst_entry)) {
        instance = inst_entry.instance;
    }

    auto next_create = reinterpret_cast<PFN_vkCreateDevice>(
        next_gipa(instance, "vkCreateDevice"));
    if (next_create == nullptr) {
        next_create = reinterpret_cast<PFN_vkCreateDevice>(
            next_gipa(VK_NULL_HANDLE, "vkCreateDevice"));
    }
    if (next_create == nullptr) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    VkResult res = next_create(physicalDevice, pCreateInfo, pAllocator, pDevice);
    if (res != VK_SUCCESS) {
        return res;
    }

    auto next_destroy = reinterpret_cast<PFN_vkDestroyDevice>(
        next_gdpa(*pDevice, "vkDestroyDevice"));
    auto next_present = reinterpret_cast<PFN_vkQueuePresentKHR>(
        next_gdpa(*pDevice, "vkQueuePresentKHR"));
    put_device(*pDevice, next_gdpa, next_destroy, next_present);
    return res;
}

BOMBADIL_VK_EXPORT VKAPI_ATTR void VKAPI_CALL
vkDestroyDevice(VkDevice device, const VkAllocationCallbacks* pAllocator) {
    if (device == VK_NULL_HANDLE) return;
    DeviceEntry entry = {};
    if (remove_device(device, &entry) && entry.next_destroy != nullptr) {
        entry.next_destroy(device, pAllocator);
    }
}

BOMBADIL_VK_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL
vkGetDeviceProcAddr(VkDevice device, const char* pName) {
    if (pName == nullptr) return nullptr;

    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkGetDeviceProcAddr);
    }
    if (strcmp(pName, "vkDestroyDevice") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkDestroyDevice);
    }
    if (strcmp(pName, "vkQueuePresentKHR") == 0) {
        if (device == VK_NULL_HANDLE) return nullptr;
        DeviceEntry entry = {};
        if (!get_device(device, &entry)) return nullptr;
        if (entry.next_queue_present != nullptr) {
            return reinterpret_cast<PFN_vkVoidFunction>(&hook_vkQueuePresentKHR);
        }
        if (entry.next_gdpa != nullptr &&
            entry.next_gdpa(device, pName) != nullptr) {
            return reinterpret_cast<PFN_vkVoidFunction>(&hook_vkQueuePresentKHR);
        }
        return nullptr;
    }

    if (device == VK_NULL_HANDLE) return nullptr;
    DeviceEntry entry = {};
    if (get_device(device, &entry) && entry.next_gdpa != nullptr) {
        return entry.next_gdpa(device, pName);
    }
    return nullptr;
}

BOMBADIL_VK_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL
vkGetInstanceProcAddr(VkInstance instance, const char* pName) {
    if (pName == nullptr) return nullptr;

    if (strcmp(pName, "vkGetInstanceProcAddr") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkGetInstanceProcAddr);
    }
    if (strcmp(pName, "vkCreateInstance") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkCreateInstance);
    }
    if (strcmp(pName, "vkDestroyInstance") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkDestroyInstance);
    }
    if (strcmp(pName, "vkCreateDevice") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkCreateDevice);
    }
    if (strcmp(pName, "vkDestroyDevice") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkDestroyDevice);
    }
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(&vkGetDeviceProcAddr);
    }
    if (strcmp(pName, "vkQueuePresentKHR") == 0) {
        if (instance == VK_NULL_HANDLE) return nullptr;
        InstanceEntry entry = {};
        if (get_instance(instance, &entry) && entry.next_gipa != nullptr &&
            entry.next_gipa(instance, pName) != nullptr) {
            return reinterpret_cast<PFN_vkVoidFunction>(&hook_vkQueuePresentKHR);
        }
        return nullptr;
    }
    if (strcmp(pName, "vkEnumerateInstanceLayerProperties") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(
            &vkEnumerateInstanceLayerProperties);
    }
    if (strcmp(pName, "vkEnumerateDeviceLayerProperties") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(
            &vkEnumerateDeviceLayerProperties);
    }
    if (strcmp(pName, "vkEnumerateInstanceExtensionProperties") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(
            &vkEnumerateInstanceExtensionProperties);
    }
    if (strcmp(pName, "vkEnumerateDeviceExtensionProperties") == 0) {
        return reinterpret_cast<PFN_vkVoidFunction>(
            &vkEnumerateDeviceExtensionProperties);
    }

    if (instance == VK_NULL_HANDLE) return nullptr;
    InstanceEntry entry = {};
    if (get_instance(instance, &entry) && entry.next_gipa != nullptr) {
        return entry.next_gipa(instance, pName);
    }
    return nullptr;
}

BOMBADIL_VK_EXPORT VKAPI_ATTR VkResult VKAPI_CALL
vkNegotiateLoaderLayerInterfaceVersion(
    VkNegotiateLayerInterface* pVersionStruct) {
    if (pVersionStruct == nullptr ||
        pVersionStruct->sType != LAYER_NEGOTIATE_INTERFACE_STRUCT) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    g_ipc.ensure_started();

    if (pVersionStruct->loaderLayerInterfaceVersion > 2) {
        pVersionStruct->loaderLayerInterfaceVersion = 2;
    }
    pVersionStruct->pfnGetInstanceProcAddr = &vkGetInstanceProcAddr;
    pVersionStruct->pfnGetDeviceProcAddr = &vkGetDeviceProcAddr;
    pVersionStruct->pfnGetPhysicalDeviceProcAddr = nullptr;
    return VK_SUCCESS;
}

}  // extern "C"
