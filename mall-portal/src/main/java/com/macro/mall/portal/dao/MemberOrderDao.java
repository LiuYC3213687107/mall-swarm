package com.macro.mall.portal.dao;

import com.macro.mall.portal.service.MemberOrders.Filter;

import org.apache.ibatis.annotations.*;

import java.util.List;

public interface MemberOrderDao {
    @Select(
            """
<script>
SELECT o.id FROM oms_order o WHERE o.member_id=#{owner} AND o.delete_status=0
<if test="f.number != null">AND o.order_sn=#{f.number}</if>
<if test="f.suffix != null">AND RIGHT(o.order_sn,CHAR_LENGTH(#{f.suffix}))=#{f.suffix}</if>
<if test="f.status != null">AND o.status=#{f.status}</if>
<if test="f.start != null">AND o.create_time &gt;= #{f.start}</if>
<if test="f.end != null">AND o.create_time &lt; #{f.end}</if>
<if test="f.min != null">AND o.pay_amount &gt;= #{f.min}</if>
<if test="f.max != null">AND o.pay_amount &lt;= #{f.max}</if>
<if test="f.product != null or f.keyword != null">
  AND EXISTS (SELECT 1 FROM oms_order_item i WHERE i.order_id=o.id
  <if test="f.product != null">AND i.product_id=#{f.product}</if>
  <if test="f.keyword != null">AND LOCATE(#{f.keyword},i.product_name)>0</if>)
</if>
ORDER BY o.create_time DESC,o.id DESC LIMIT #{offset},#{limit}
</script>
""")
    List<Long> selectPage(
            @Param("owner") long owner,
            @Param("f") Filter filter,
            @Param("offset") int offset,
            @Param("limit") int limit);
}
