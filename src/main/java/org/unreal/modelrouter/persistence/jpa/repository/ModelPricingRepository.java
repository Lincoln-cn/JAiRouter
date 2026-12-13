package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.ModelPricingEntity;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 模型价格仓库。
 *
 * <p>查价是「取用量发生时间当时生效的那一档」，因此按 {@code effectiveFrom} 倒序取第一条，
 * 而不是按 id 或更新时间 —— 补录一条回溯到上个月的价格时，id 更大但不应影响今天的查价。</p>
 *
 * @author JAiRouter Team
 */
@Repository
public interface ModelPricingRepository extends JpaRepository<ModelPricingEntity, Long> {

    /**
     * 查询某供应商某模型在给定时间点生效的价格。
     *
     * @param provider    供应商
     * @param modelName   模型名
     * @param at          查询时间点
     * @return 生效价格；未配置时为空
     */
    Optional<ModelPricingEntity> findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
            String provider, String modelName, LocalDateTime at);

    /**
     * 查询某供应商某模型全部价格行（管理面用），按生效时间倒序。
     *
     * @param provider  供应商
     * @param modelName 模型名
     * @return 价格历史
     */
    List<ModelPricingEntity> findByProviderIgnoreCaseAndModelNameIgnoreCaseOrderByEffectiveFromDesc(
            String provider, String modelName);

    /**
     * 查询全部价格行，按供应商、模型、生效时间倒序（管理面列表用）。
     *
     * @return 全部价格行
     */
    List<ModelPricingEntity> findAllByOrderByProviderAscModelNameAscEffectiveFromDesc();

    /**
     * 查询某供应商的全部价格行（管理面单维过滤用），按模型、生效时间倒序。
     *
     * @param provider 供应商
     * @return 该供应商的价格行
     */
    List<ModelPricingEntity> findByProviderIgnoreCaseOrderByModelNameAscEffectiveFromDesc(String provider);

    /**
     * 查询某模型的全部价格行（管理面单维过滤用），按供应商、生效时间倒序。
     *
     * @param modelName 模型名
     * @return 该模型的价格行
     */
    List<ModelPricingEntity> findByModelNameIgnoreCaseOrderByProviderAscEffectiveFromDesc(String modelName);

    /**
     * 按唯一键（provider + modelName + effectiveFrom）查一行，用于导入时判断是否存在。
     */
    Optional<ModelPricingEntity> findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
            String provider, String modelName, LocalDateTime effectiveFrom);
}
