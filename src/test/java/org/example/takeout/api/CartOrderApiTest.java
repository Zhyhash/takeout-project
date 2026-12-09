package org.example.takeout.api;

import com.github.pagehelper.PageInfo;
import org.example.takeout.Cart.DTO.AddCartDTO;
import org.example.takeout.Cart.DTO.UpdateCartDTO;
import org.example.takeout.Common.Exception.BusinessException;
import org.example.takeout.Common.Result.ResultCodeEnum;
import org.example.takeout.Common.Utils.MyScurity.JWTUtils;
import org.example.takeout.Order.DTO.CreateOrderDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CartOrderApiTest extends AbstractMockMvcApiTest {

    @Autowired
    CartOrderApiTest(JWTUtils jwtUtils, WebApplicationContext webApplicationContext) {
        super(jwtUtils, webApplicationContext);
    }

    @Test
    void addCartItemReturnsCartItem() throws Exception {
        AddCartDTO dto = addCartDTO();
        when(cartService.add(any(AddCartDTO.class))).thenReturn(cartVO(401L));

        mockMvc.perform(post("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data.id").value(401));
    }

    @Test
    void addCartItemRejectsMissingProductId() throws Exception {
        AddCartDTO dto = new AddCartDTO();

        mockMvc.perform(post("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void addCartItemRejectsNonPositiveProductId() throws Exception {
        AddCartDTO dto = addCartDTO();
        dto.setProductId(0L);

        mockMvc.perform(post("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(cartService, never()).add(any(AddCartDTO.class));
    }

    @Test
    void addCartItemRejectsMissingToken() throws Exception {
        mockMvc.perform(post("/cart/items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(addCartDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(UNAUTHORIZED));
    }

    @Test
    void addCartItemRejectsInvalidToken() throws Exception {
        mockMvc.perform(post("/cart/items")
                        .header("Authorization", invalidBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(addCartDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(UNAUTHORIZED));
    }

    @Test
    void addCartItemRejectsMerchantToken() throws Exception {
        mockMvc.perform(post("/cart/items")
                        .header("Authorization", merchantBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(addCartDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(UNAUTHORIZED));
    }

    @Test
    void addCartItemReturnsBusinessErrorWhenProductMissing() throws Exception {
        when(cartService.add(any(AddCartDTO.class))).thenThrow(businessError("product missing"));

        mockMvc.perform(post("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(addCartDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    @Test
    void addCartItemRejectsRepeatedOverStockAdd() throws Exception {
        when(cartService.add(any(AddCartDTO.class))).thenThrow(businessError("over stock"));

        mockMvc.perform(post("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(addCartDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    @Test
    void listCartItemsReturnsCart() throws Exception {
        when(cartService.list()).thenReturn(cartListVO());

        mockMvc.perform(get("/cart/items")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data.items[0].id").value(401))
                .andExpect(jsonPath("$.data.totalAmount").value(25.00))
                .andExpect(jsonPath("$.data.canBuy").value(true))
                .andExpect(jsonPath("$.data.invalidReason").value(""));
    }

    @Test
    void updateCartQuantityReturnsUpdatedCartItem() throws Exception {
        UpdateCartDTO dto = updateCartDTO();
        when(cartService.update(any(UpdateCartDTO.class))).thenReturn(cartVO(401L));

        mockMvc.perform(patch("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data.quantity").value(2));
    }

    @Test
    void updateCartQuantityRejectsIllegalQuantityChange() throws Exception {
        UpdateCartDTO dto = updateCartDTO();
        dto.setQuantityChange(2);

        mockMvc.perform(patch("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(cartService, never()).update(any(UpdateCartDTO.class));
    }

    @Test
    void updateCartQuantityRejectsZeroQuantityChangeAtDtoBoundary() throws Exception {
        UpdateCartDTO dto = updateCartDTO();
        dto.setQuantityChange(0);

        mockMvc.perform(patch("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(cartService, never()).update(any(UpdateCartDTO.class));
    }

    @Test
    void updateCartQuantityRejectsNonPositiveCartItemId() throws Exception {
        UpdateCartDTO dto = updateCartDTO();
        dto.setCartItemId(0L);

        mockMvc.perform(patch("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(cartService, never()).update(any(UpdateCartDTO.class));
    }

    @Test
    void updateCartQuantityReturnsBusinessErrorWhenItemMissing() throws Exception {
        when(cartService.update(any(UpdateCartDTO.class))).thenThrow(businessError("cart item missing"));

        mockMvc.perform(patch("/cart/items")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(updateCartDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    @Test
    void deleteCartItemsReturnsSuccess() throws Exception {
        mockMvc.perform(delete("/cart/items")
                        .header("Authorization", userBearer())
                        .param("ids", "401", "402"))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data").value("success"));
    }

    @Test
    void deleteCartItemsRejectsMissingIds() throws Exception {
        mockMvc.perform(delete("/cart/items")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void deleteCartItemsRejectsNonPositiveId() throws Exception {
        mockMvc.perform(delete("/cart/items")
                        .header("Authorization", userBearer())
                        .param("ids", "401", "0"))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(cartService, never()).delete(any());
    }

    @Test
    void deleteCartItemsRejectsDuplicateIds() throws Exception {
        mockMvc.perform(delete("/cart/items")
                        .header("Authorization", userBearer())
                        .param("ids", "401", "401"))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(cartService, never()).delete(any());
    }

    @Test
    void clearCartReturnsSuccess() throws Exception {
        mockMvc.perform(delete("/cart/items/all")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS));
    }

    @Test
    void createOrderReturnsOrderNo() throws Exception {
        when(orderService.createOrder(any(CreateOrderDTO.class))).thenReturn(createOrderVO());

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(orderDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data.orderId").value(501))
                .andExpect(jsonPath("$.data.orderNo").value("ORD-TEST-001"));
    }

    @Test
    void createOrderStopsBeforeServiceWhenRateLimited() throws Exception {
        when(orderCreateRateLimiter.tryAcquire(101L)).thenReturn(false);

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(orderDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(1001));

        verify(orderService, never()).createOrder(any(CreateOrderDTO.class));
    }

    @Test
    void createOrderRejectsBlankReceiverName() throws Exception {
        CreateOrderDTO dto = orderDTO();
        dto.setReceiverName("");

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void createOrderRejectsTooLongReceiverName() throws Exception {
        CreateOrderDTO dto = orderDTO();
        dto.setReceiverName("x".repeat(21));

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void createOrderRejectsTooLongReceiverAddress() throws Exception {
        CreateOrderDTO dto = orderDTO();
        dto.setReceiverAddress("x".repeat(256));

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void createOrderRejectsInvalidPhone() throws Exception {
        CreateOrderDTO dto = orderDTO();
        dto.setReceiverPhone("12345");

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void createOrderRejectsMissingDeliveryCoordinates() throws Exception {
        CreateOrderDTO dto = orderDTO();
        dto.setLongitude(null);

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(orderService, never()).createOrder(any(CreateOrderDTO.class));
    }

    @ParameterizedTest
    @CsvSource({
            "longitude,180.0001",
            "longitude,-180.0001",
            "latitude,90.0001",
            "latitude,-90.0001"
    })
    void createOrderRejectsCoordinatesOutsideGeographicRanges(String coordinate, String value)
            throws Exception {
        CreateOrderDTO dto = orderDTO();
        if ("longitude".equals(coordinate)) {
            dto.setLongitude(new BigDecimal(value));
        } else {
            dto.setLatitude(new BigDecimal(value));
        }

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dto)))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        verify(orderService, never()).createOrder(any(CreateOrderDTO.class));
    }

    @Test
    void createOrderRejectsMissingToken() throws Exception {
        mockMvc.perform(post("/order")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(orderDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(UNAUTHORIZED));
    }

    @Test
    void createOrderReturnsCartEmptyCodeForBusinessError() throws Exception {
        when(orderService.createOrder(any(CreateOrderDTO.class)))
                .thenThrow(new BusinessException(ResultCodeEnum.CART_EMPTY, "购物车为空，无法创建订单"));

        mockMvc.perform(post("/order")
                        .header("Authorization", userBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(orderDTO())))
                .andExpect(status().isOk())
                .andExpect(resultCode(ResultCodeEnum.CART_EMPTY.getCode()));
    }

    @Test
    void listOrdersReturnsPage() throws Exception {
        when(orderService.listOrders(1, 10)).thenReturn(new PageInfo<>(List.of(orderVO(501L))));

        mockMvc.perform(get("/order")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data.list[0].id").value(501))
                .andExpect(jsonPath("$.data.list[0].status").value(0))
                .andExpect(jsonPath("$.data.list[0].statusDesc").value("待支付"));
    }

    @Test
    void listOrdersRejectsIllegalPageSize() throws Exception {
        mockMvc.perform(get("/order")
                        .header("Authorization", userBearer())
                        .param("pageSize", "101"))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void listOrdersRejectsNonPositivePageNum() throws Exception {
        mockMvc.perform(get("/order")
                        .header("Authorization", userBearer())
                        .param("pageNum", "0"))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void listOrdersRejectsNonPositivePageSize() throws Exception {
        mockMvc.perform(get("/order")
                        .header("Authorization", userBearer())
                        .param("pageSize", "0"))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void getOrderDetailReturnsDetail() throws Exception {
        when(orderService.searchOrderDetailById(501L)).thenReturn(orderDetailVO(501L));

        mockMvc.perform(get("/order/501")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS))
                .andExpect(jsonPath("$.data.id").value(501))
                .andExpect(jsonPath("$.data.status").value(0))
                .andExpect(jsonPath("$.data.statusDesc").value("待支付"));
    }

    @Test
    void getOrderDetailReturnsBusinessErrorWhenMissing() throws Exception {
        when(orderService.searchOrderDetailById(999L)).thenThrow(businessError("order missing"));

        mockMvc.perform(get("/order/999")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    @Test
    void orderEndpointsRejectZeroId() throws Exception {
        mockMvc.perform(get("/order/0")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        mockMvc.perform(patch("/order/0/cancel")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        mockMvc.perform(patch("/order/0/pay")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));

        mockMvc.perform(patch("/order/0/confirm")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(PARAM_ERROR));
    }

    @Test
    void cancelOrderReturnsSuccess() throws Exception {
        mockMvc.perform(patch("/order/501/cancel")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS));
    }

    @Test
    void cancelOrderRejectsNonCancellableStatus() throws Exception {
        doThrow(businessError("status mismatch")).when(orderService).cancelOrder(501L);

        mockMvc.perform(patch("/order/501/cancel")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    @Test
    void payOrderReturnsSuccess() throws Exception {
        mockMvc.perform(patch("/order/501/pay")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS));
    }

    @Test
    void payOrderRejectsRepeatedSubmit() throws Exception {
        doThrow(businessError("already paid")).when(orderService).payOrder(501L);

        mockMvc.perform(patch("/order/501/pay")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    @Test
    void confirmOrderReturnsSuccess() throws Exception {
        mockMvc.perform(patch("/order/501/confirm")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(SUCCESS));
    }

    @Test
    void confirmOrderRejectsRepeatedSubmit() throws Exception {
        doThrow(businessError("status mismatch")).when(orderService).checkedOrder(501L);

        mockMvc.perform(patch("/order/501/confirm")
                        .header("Authorization", userBearer()))
                .andExpect(status().isOk())
                .andExpect(resultCode(BUSINESS_ERROR));
    }

    private AddCartDTO addCartDTO() {
        AddCartDTO dto = new AddCartDTO();
        dto.setProductId(301L);
        return dto;
    }

    private UpdateCartDTO updateCartDTO() {
        UpdateCartDTO dto = new UpdateCartDTO();
        dto.setCartItemId(401L);
        dto.setQuantityChange(1);
        return dto;
    }

    private CreateOrderDTO orderDTO() {
        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId(UUID.randomUUID().toString());
        dto.setReceiverName("Tester");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("No.1 Test Road");
        dto.setRemark("no spice");
        dto.setLongitude(new BigDecimal("121.4737"));
        dto.setLatitude(new BigDecimal("31.2304"));
        return dto;
    }
}
