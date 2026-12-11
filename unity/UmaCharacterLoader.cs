// UmaCharacterLoader.cs — 角色拼装：body + head 两 bundle 两 prefab，按骨骼名合并（MergeBone）
//
// body 与 head 在官方资源里是两个独立 bundle 的两个 prefab，各自一副骨架。
// 直接各自 Instantiate → head 跟不上 body 姿势。
// 做法：以 body 骨骼层级为准建「名字 → Transform」索引，把 head 的 SMR.bones 与 rootBone
// 按名字替换成 body 的骨骼。必须按名字而非 pathID（两 bundle 分别构建，pathID 不通用）。
using System;
using System.Collections.Generic;
using UnityEngine;
using Object = UnityEngine.Object;

namespace UmaMeta.Assets
{
    public static class UmaCharacterLoader
    {
        private const string CharaRoot = "3d/chara";

        public static GameObject LoadCharacter(string bodyPrefabName, string headPrefabName, Transform parent)
        {
            return LoadCharacter(bodyPrefabName, null, headPrefabName, null, parent);
        }

        public static GameObject LoadCharacter(string bodyPrefabName, string bodyAssetPath,
                                              string headPrefabName, string headAssetPath,
                                              Transform parent)
        {
            if (string.IsNullOrEmpty(bodyPrefabName))
            {
                Debug.LogError("[UmaCharacterLoader] bodyPrefabName 为空");
                return null;
            }

            string bodyPath = string.IsNullOrEmpty(bodyAssetPath) ? BodyAssetPathOf(bodyPrefabName) : bodyAssetPath;
            GameObject body = InstantiatePart(bodyPrefabName, bodyPath, parent);
            if (body == null) return null;
            body.name = bodyPrefabName + " (body)";

            if (string.IsNullOrEmpty(headPrefabName))
            {
                Debug.LogWarning("[UmaCharacterLoader] 未指定 head，只返回 body: " + bodyPrefabName);
                return body;
            }

            string headPath = string.IsNullOrEmpty(headAssetPath) ? HeadAssetPathOf(headPrefabName) : headAssetPath;
            GameObject head = InstantiatePart(headPrefabName, headPath, null);
            if (head == null)
            {
                Debug.LogWarning("[UmaCharacterLoader] head 加载失败，仅显示 body: " + headPrefabName);
                return body;
            }
            head.name = headPrefabName + " (head)";

            int remapped = MergeBone(body, head);

            Transform attach = parent != null ? parent : body.transform.parent;
            head.transform.SetParent(attach, false);
            head.transform.localPosition = Vector3.zero;
            head.transform.localRotation = Quaternion.identity;
            head.transform.localScale = Vector3.one;

            if (remapped == 0)
                Debug.LogError("[UmaCharacterLoader] MergeBone 一根骨骼都没换上，检查 body/head 是否同一角色");
            return body;
        }

        /// <summary>把 head 的蒙皮骨骼重绑到 body 骨架上，返回成功重绑数。</summary>
        public static int MergeBone(GameObject bodyRoot, GameObject headRoot)
        {
            if (bodyRoot == null || headRoot == null)
            {
                Debug.LogError("[UmaCharacterLoader] MergeBone 参数为空");
                return 0;
            }

            Dictionary<string, Transform> bodyBones = BuildBoneMap(bodyRoot.transform);
            SkinnedMeshRenderer[] renderers = headRoot.GetComponentsInChildren<SkinnedMeshRenderer>(true);

            int remapped = 0;
            int missing = 0;

            for (int r = 0; r < renderers.Length; r++)
            {
                SkinnedMeshRenderer smr = renderers[r];
                if (smr == null) continue;
                if (smr.sharedMesh == null)
                {
                    Debug.LogWarning("[UmaCharacterLoader] SMR 没有 mesh: " + smr.name);
                    continue;
                }

                Transform[] bones = smr.bones;   // 每次取都是新数组，改完必须赋回
                bool dirty = false;

                for (int i = 0; i < bones.Length; i++)
                {
                    Transform src = bones[i];
                    if (src == null) { missing++; continue; }
                    Transform dst;
                    if (bodyBones.TryGetValue(src.name, out dst))
                    {
                        if (dst != src) { bones[i] = dst; dirty = true; remapped++; }
                    }
                    else missing++;
                }
                if (dirty) smr.bones = bones;

                if (smr.rootBone != null)
                {
                    Transform rootBone;
                    if (bodyBones.TryGetValue(smr.rootBone.name, out rootBone)) smr.rootBone = rootBone;
                    else Debug.LogWarning("[UmaCharacterLoader] rootBone 在 body 上找不到: " + smr.rootBone.name);
                }
                else Debug.LogWarning("[UmaCharacterLoader] rootBone 为空: " + smr.name);

                // 换骨架后包围盒按老骨架算，不更新会被视锥错误剔除
                smr.updateWhenOffscreen = true;
            }

            Debug.Log(string.Format("[UmaCharacterLoader] MergeBone: renderer={0} 重绑={1} 未匹配={2}",
                renderers.Length, remapped, missing));
            return remapped;
        }

        public static string BodyAssetPathOf(string prefabName) { return CharaAssetPathOf("body", prefabName); }
        public static string HeadAssetPathOf(string prefabName) { return CharaAssetPathOf("head", prefabName); }

        private static string CharaAssetPathOf(string part, string prefabName)
        {
            if (string.IsNullOrEmpty(prefabName)) return null;
            string id = prefabName;
            if (id.StartsWith("pfb_", StringComparison.Ordinal)) id = id.Substring(4);
            return CharaRoot + "/" + part + "/" + id + "/" + prefabName;
        }

        private static Dictionary<string, Transform> BuildBoneMap(Transform root)
        {
            Dictionary<string, Transform> map = new Dictionary<string, Transform>(StringComparer.Ordinal);
            Transform[] all = root.GetComponentsInChildren<Transform>(true);
            for (int i = 0; i < all.Length; i++)
            {
                Transform t = all[i];
                if (t == null || string.IsNullOrEmpty(t.name)) continue;
                if (!map.ContainsKey(t.name)) map[t.name] = t;
            }
            return map;
        }

        private static GameObject InstantiatePart(string prefabName, string assetPath, Transform parent)
        {
            if (string.IsNullOrEmpty(assetPath))
            {
                Debug.LogError("[UmaCharacterLoader] 资源路径为空: " + prefabName);
                return null;
            }
            string bundleLocal;
            if (!UmaAssetResolver.Verify(assetPath, out bundleLocal)) return null;

            AssetBundle bundle = UmaBundleLoader.LoadCached(bundleLocal);
            if (bundle == null) return null;

            GameObject prefab = bundle.LoadAsset<GameObject>(prefabName);
            if (prefab == null)
            {
                Debug.LogError("[UmaCharacterLoader] bundle 内没有该 prefab: " + prefabName + " @ " + bundleLocal);
                return null;
            }
            return Object.Instantiate(prefab, parent, false);
        }
    }
}
